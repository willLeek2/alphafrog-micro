package world.willfrog.alphafrogmicro.frontend.service;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.mail.MailSendException;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import world.willfrog.alphafrogmicro.frontend.config.PasswordResetProperties;

import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class PasswordResetMailServiceTest {

    private static final String RAW_TOKEN = "rawtoken-123";
    private static final String RESET_BASE_URL = "http://172.27.49.47:18200/reset-password";
    private static final String MAIL_FROM = "no-reply@alphafrog.test";
    private static final Pattern ISO_UTC_PATTERN =
            Pattern.compile("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(?:\\.\\d+)?Z");

    @Mock
    private ObjectProvider<JavaMailSender> mailSenderProvider;
    @Mock
    private JavaMailSender mailSender;

    private PasswordResetProperties properties;
    private PasswordResetMailService service;

    @BeforeEach
    void setUp() {
        properties = new PasswordResetProperties();
        properties.setEnabled(true);
        properties.setResetBaseUrl(RESET_BASE_URL);
        properties.setMailFrom(MAIL_FROM);
        service = new PasswordResetMailService(properties, mailSenderProvider);
    }

    @Test
    void sendPasswordReset_deliversExpectedMessage() {
        when(mailSenderProvider.getIfAvailable()).thenReturn(mailSender);

        service.sendPasswordReset(validTask());

        ArgumentCaptor<SimpleMailMessage> captor = ArgumentCaptor.forClass(SimpleMailMessage.class);
        verify(mailSender).send(captor.capture());
        SimpleMailMessage message = captor.getValue();
        assertEquals(MAIL_FROM, message.getFrom());
        assertArrayEquals(new String[]{"alice@example.com"}, message.getTo());
        assertEquals("AlphaFrog 密码重置", message.getSubject());
        assertTrue(message.getText().contains(RESET_BASE_URL + "?token=" + RAW_TOKEN));
        assertTrue(message.getText().contains("如非本人操作请忽略本邮件"));
    }

    @Test
    void sendPasswordReset_usesAmpersandWhenBaseUrlAlreadyHasQuery() {
        properties.setResetBaseUrl(RESET_BASE_URL + "?lang=zh");
        when(mailSenderProvider.getIfAvailable()).thenReturn(mailSender);

        service.sendPasswordReset(validTask());

        ArgumentCaptor<SimpleMailMessage> captor = ArgumentCaptor.forClass(SimpleMailMessage.class);
        verify(mailSender).send(captor.capture());
        String text = captor.getValue().getText();
        assertTrue(text.contains(RESET_BASE_URL + "?lang=zh&token=" + RAW_TOKEN));
        assertFalse(text.contains("?lang=zh?token="));
    }

    @Test
    void sendPasswordChangedNotice_deliversExpectedMessage() {
        when(mailSenderProvider.getIfAvailable()).thenReturn(mailSender);

        service.sendPasswordChangedNotice("alice@example.com", "a***e");

        ArgumentCaptor<SimpleMailMessage> captor = ArgumentCaptor.forClass(SimpleMailMessage.class);
        verify(mailSender).send(captor.capture());
        SimpleMailMessage message = captor.getValue();
        assertEquals(MAIL_FROM, message.getFrom());
        assertArrayEquals(new String[]{"alice@example.com"}, message.getTo());
        assertEquals("AlphaFrog 密码已修改", message.getSubject());
        assertTrue(ISO_UTC_PATTERN.matcher(message.getText()).find());
        assertTrue(message.getText().contains("如非本人操作请立即联系管理员"));
    }

    @Test
    void logsAndTaskToString_doNotContainRawTokenOrRawEmail() {
        when(mailSenderProvider.getIfAvailable()).thenReturn(mailSender);
        PasswordResetMailService.PasswordResetMailTask task = validTask();

        List<String> messages = captureLogs(() -> {
            service.sendPasswordReset(task);
            service.sendPasswordChangedNotice("alice@example.com", "a***e");
        });

        assertFalse(messages.isEmpty());
        assertTrue(messages.stream().noneMatch(message -> message.contains(RAW_TOKEN)));
        assertTrue(messages.stream().noneMatch(message -> message.contains("token=")));
        assertTrue(messages.stream().noneMatch(message -> message.contains("alice@example.com")));
        assertTrue(messages.stream().anyMatch(message -> message.contains("status=DELIVERED")));
        assertTrue(messages.stream().anyMatch(message -> message.contains("a***@example.com")));

        String taskText = task.toString();
        assertFalse(taskText.contains(RAW_TOKEN));
        assertFalse(taskText.contains("alice@example.com"));
        assertTrue(taskText.contains("a***e"));
        assertTrue(taskText.contains("abcdef12"));
    }

    @Test
    void shouldSendFalse_skipsMailAndLogsSkipped() {
        PasswordResetMailService.PasswordResetMailTask task =
                new PasswordResetMailService.PasswordResetMailTask(
                        false, "alice@example.com", RAW_TOKEN, "a***e", "abcdef12");

        List<String> messages = captureLogs(() -> service.sendPasswordReset(task));

        verify(mailSender, never()).send(any(SimpleMailMessage.class));
        verify(mailSenderProvider, never()).getIfAvailable();
        assertTrue(messages.stream().anyMatch(message -> message.contains("status=SKIPPED")));
        assertTrue(messages.stream().noneMatch(message -> message.contains(RAW_TOKEN)));
    }

    @Test
    void missingMailSender_skipsWithoutException() {
        when(mailSenderProvider.getIfAvailable()).thenReturn(null);

        List<String> messages = captureLogs(() ->
                assertDoesNotThrow(() -> service.sendPasswordReset(validTask())));

        verify(mailSender, never()).send(any(SimpleMailMessage.class));
        assertTrue(messages.stream().anyMatch(message ->
                message.contains("mail sender is unavailable") && message.contains("status=SKIPPED")));
    }

    @Test
    void javaMailSenderImplWithBlankHost_isTreatedAsUnavailable() {
        JavaMailSenderImpl blankHost = new JavaMailSenderImpl();
        blankHost.setHost("");
        JavaMailSenderImpl defaultHost = new JavaMailSenderImpl();
        defaultHost.setHost(null);
        JavaMailSenderImpl blankHostSubclass = new JavaMailSenderImpl() {
        };
        blankHostSubclass.setHost("   ");
        when(mailSenderProvider.getIfAvailable()).thenReturn(blankHost, defaultHost, blankHostSubclass);

        List<String> messages = captureLogs(() -> {
            assertDoesNotThrow(() -> service.sendPasswordReset(validTask()));
            assertDoesNotThrow(() -> service.sendPasswordReset(validTask()));
            assertDoesNotThrow(() -> service.sendPasswordReset(validTask()));
        });

        assertEquals(3, messages.stream().filter(message ->
                message.contains("mail sender is unavailable") && message.contains("status=SKIPPED")).count());
    }

    @Test
    void blankResetBaseUrl_skipsWithoutSend() {
        properties.setResetBaseUrl("   ");

        List<String> messages = captureLogs(() -> service.sendPasswordReset(validTask()));

        verify(mailSenderProvider, never()).getIfAvailable();
        verify(mailSender, never()).send(any(SimpleMailMessage.class));
        assertTrue(messages.stream().anyMatch(message ->
                message.contains("reset base url is not configured") && message.contains("status=SKIPPED")));
    }

    @Test
    void sendPasswordReset_retriesOnceThenSucceeds() {
        when(mailSenderProvider.getIfAvailable()).thenReturn(mailSender);
        doThrow(new MailSendException("temporary failure")).doNothing()
                .when(mailSender).send(any(SimpleMailMessage.class));

        List<String> messages = captureLogs(() -> service.sendPasswordReset(validTask()));

        verify(mailSender, times(2)).send(any(SimpleMailMessage.class));
        assertTrue(messages.stream().anyMatch(message -> message.contains("status=DELIVERED")));
        assertTrue(messages.stream().noneMatch(message -> message.contains("status=FAILED")));
    }

    @Test
    void sendPasswordReset_twoFailures_logsWarningWithExceptionClassOnlyAndDoesNotThrow() {
        when(mailSenderProvider.getIfAvailable()).thenReturn(mailSender);
        doThrow(new MailSendException("smtp-secret-detail"))
                .when(mailSender).send(any(SimpleMailMessage.class));

        List<String> messages = captureLogs(() ->
                assertDoesNotThrow(() -> service.sendPasswordReset(validTask())));

        verify(mailSender, times(2)).send(any(SimpleMailMessage.class));
        assertTrue(messages.stream().anyMatch(message ->
                message.contains("status=FAILED") && message.contains("MailSendException")));
        assertTrue(messages.stream().noneMatch(message -> message.contains("smtp-secret-detail")));
    }

    @Test
    void sendPasswordReset_usesConfiguredTokenTtlMinutes() {
        properties.setTokenTtlMinutes(10);
        when(mailSenderProvider.getIfAvailable()).thenReturn(mailSender);

        service.sendPasswordReset(validTask());

        ArgumentCaptor<SimpleMailMessage> captor = ArgumentCaptor.forClass(SimpleMailMessage.class);
        verify(mailSender).send(captor.capture());
        String text = captor.getValue().getText();
        assertTrue(text.contains("请在 10 分钟内"));
        assertFalse(text.contains("30 分钟"));
    }

    @Test
    void sendPasswordChangedNotice_doesNotRequireResetBaseUrl() {
        properties.setResetBaseUrl("   ");
        when(mailSenderProvider.getIfAvailable()).thenReturn(mailSender);

        service.sendPasswordChangedNotice("alice@example.com", "a***e");

        ArgumentCaptor<SimpleMailMessage> captor = ArgumentCaptor.forClass(SimpleMailMessage.class);
        verify(mailSender).send(captor.capture());
        assertEquals("AlphaFrog 密码已修改", captor.getValue().getSubject());
        assertTrue(captor.getValue().getText().contains("修改成功"));
    }

    @Test
    void sendPasswordChangedNotice_skipsInvalidOrBlankEmail() {
        List<String> messages = captureLogs(() -> {
            for (String email : Arrays.asList(null, "", "   ", "not-an-email")) {
                service.sendPasswordChangedNotice(email, "a***e");
            }
        });

        verify(mailSenderProvider, never()).getIfAvailable();
        verify(mailSender, never()).send(any(SimpleMailMessage.class));
        assertEquals(4, messages.stream().filter(message ->
                message.contains("recipient email is invalid") && message.contains("status=SKIPPED")).count());
    }

    private static PasswordResetMailService.PasswordResetMailTask validTask() {
        return new PasswordResetMailService.PasswordResetMailTask(
                true, "alice@example.com", RAW_TOKEN, "a***e", "abcdef12");
    }

    private static List<String> captureLogs(Runnable action) {
        Logger logger = (Logger) LoggerFactory.getLogger(PasswordResetMailService.class);
        Level previousLevel = logger.getLevel();
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        logger.setLevel(Level.TRACE);
        try {
            action.run();
            return appender.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
        } finally {
            logger.detachAppender(appender);
            logger.setLevel(previousLevel);
        }
    }
}
