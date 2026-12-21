package world.willfrog.externalinfo.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.PreparedStatementSetter;
import org.springframework.jdbc.core.RowMapper;
import world.willfrog.externalinfo.config.SearchLlmProperties;

import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class MarketNewsServiceLocalQueryTest {

    @Mock
    private SearchLlmLocalConfigLoader localConfigLoader;

    @Mock
    private JdbcTemplate jdbcTemplate;

    private MarketNewsService service;

    @BeforeEach
    void setUp() {
        service = new MarketNewsService(new ObjectMapper(), new SearchLlmProperties(), localConfigLoader, jdbcTemplate);
    }

    @Test
    void buildUsNewsSql_aaplUsMatchesBareAndUsFormsSeparately() {
        MarketNewsService.UsNewsSql sql = service.buildUsNewsSql(new MarketNewsService.MarketNewsQuery(
                "", List.of(), 8, "", "", List.of("AAPL.US"), List.of()));

        assertTrue(sql.sql().contains("tickers_json @> ?::jsonb OR tickers_json @> ?::jsonb"));
        assertFalse(sql.sql().contains("@> '[\"AAPL\",\"AAPL.US\"]'"));
        assertEquals(List.of("[\"AAPL\"]", "[\"AAPL.US\"]"), sql.binds());
        assertEquals(8, sql.limit());
        assertFalse(sql.sql().contains("tags_json @>"));
    }

    @Test
    void buildUsNewsSql_tagsUppercaseAndOrAcrossTags() {
        MarketNewsService.UsNewsSql sql = service.buildUsNewsSql(new MarketNewsService.MarketNewsQuery(
                "", List.of(), 0, "", "", List.of(), List.of("earnings", "tech")));

        assertTrue(sql.sql().contains("tags_json @> ?::jsonb OR tags_json @> ?::jsonb"));
        assertEquals(List.of("[\"EARNINGS\"]", "[\"TECH\"]"), sql.binds());
        assertEquals(20, sql.limit());
        assertFalse(sql.sql().contains("tickers_json @>"));
    }

    @Test
    void queryLocalUsMarketNews_mapsTiingoIdAndFirstTag() throws Exception {
        when(jdbcTemplate.query(anyString(), any(PreparedStatementSetter.class), any(RowMapper.class)))
                .thenAnswer(invocation -> {
                    RowMapper<MarketNewsService.MarketNewsItem> mapper = invocation.getArgument(2);
                    ResultSet rs = org.mockito.Mockito.mock(ResultSet.class);
                    when(rs.getLong("tiingo_id")).thenReturn(42L);
                    when(rs.getTimestamp("published_date")).thenReturn(Timestamp.from(Instant.parse("2024-06-01T14:30:00Z")));
                    when(rs.getString("title")).thenReturn("Apple earnings");
                    when(rs.getString("source")).thenReturn("reuters");
                    when(rs.getString("url")).thenReturn("https://example.com/n");
                    when(rs.getString("tags_json")).thenReturn("[\"EARNINGS\",\"TECH\"]");
                    return List.of(mapper.mapRow(rs, 0));
                });

        MarketNewsService.MarketNewsResult result = service.getTodayMarketNews(
                new MarketNewsService.MarketNewsQuery("", List.of(), 5, "", "", List.of("AAPL.US"), List.of()));

        assertEquals("local_us_market_news", result.provider());
        assertEquals(1, result.items().size());
        assertEquals("42", result.items().get(0).id());
        assertEquals("2024-06-01T14:30:00Z", result.items().get(0).timestamp());
        assertEquals("EARNINGS", result.items().get(0).category());
        verify(localConfigLoader, never()).current();

        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        verify(jdbcTemplate).query(sqlCaptor.capture(), any(PreparedStatementSetter.class), any(RowMapper.class));
        assertTrue(sqlCaptor.getValue().contains("alphafrog_us_market_news"));
        assertTrue(sqlCaptor.getValue().contains("tickers_json @> ?::jsonb"));
    }

    @Test
    void emptyTickersAndTags_doesNotQueryJdbc() {
        when(localConfigLoader.current()).thenReturn(Optional.empty());

        try {
            service.getTodayMarketNews(new MarketNewsService.MarketNewsQuery("", List.of(), 2, "", ""));
        } catch (RuntimeException ignored) {
            // 档案路径需要 profile；本测试只断言没有走本地 SQL。
        }
        verify(jdbcTemplate, never()).query(anyString(), any(PreparedStatementSetter.class), any(RowMapper.class));
    }
}
