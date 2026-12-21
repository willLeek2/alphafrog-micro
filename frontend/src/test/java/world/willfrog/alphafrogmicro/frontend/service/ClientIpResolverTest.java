package world.willfrog.alphafrogmicro.frontend.service;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import world.willfrog.alphafrogmicro.frontend.config.PasswordResetProperties;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ClientIpResolverTest {

    private static ClientIpResolver resolver(String trustedProxies) {
        PasswordResetProperties properties = new PasswordResetProperties();
        properties.setTrustedProxies(trustedProxies);
        return new ClientIpResolver(properties);
    }

    // MockHttpServletRequest.getRemoteAddr() returns exactly the value set via setRemoteAddr().
    private static MockHttpServletRequest request(String remoteAddr, String forwardedFor) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setRemoteAddr(remoteAddr);
        if (forwardedFor != null) {
            request.addHeader("X-Forwarded-For", forwardedFor);
        }
        return request;
    }

    @Test
    void emptyTrustedListIgnoresForwardedHeader() {
        assertEquals("198.51.100.10",
                resolver("").resolveClientIp(request("198.51.100.10", "1.2.3.4")));
    }

    @Test
    void noneValueIsTreatedAsEmptyTrustedList() {
        assertEquals("198.51.100.10",
                resolver("none").resolveClientIp(request("198.51.100.10", "1.2.3.4")));
        assertEquals("198.51.100.10",
                resolver(" NoNe ").resolveClientIp(request("198.51.100.10", "1.2.3.4")));
    }

    @Test
    void nonTrustedPeerIgnoresForwardedHeader() {
        assertEquals("192.168.1.50",
                resolver("10.0.0.1").resolveClientIp(request("192.168.1.50", "1.2.3.4")));
    }

    @Test
    void trustedProxyWithoutHeaderReturnsRemoteAddr() {
        assertEquals("10.0.0.1",
                resolver("10.0.0.1").resolveClientIp(request("10.0.0.1", null)));
    }

    @Test
    void trustedProxyReturnsRightmostUntrustedAddress() {
        assertEquals("1.2.3.4",
                resolver("10.0.0.1,10.0.0.5")
                        .resolveClientIp(request("10.0.0.1", "1.2.3.4, 10.0.0.5")));
    }

    @Test
    void multiHopTrustedChainFromRightIsSkipped() {
        assertEquals("8.8.8.8",
                resolver("10.0.0.0/8")
                        .resolveClientIp(request("10.0.0.1", "8.8.8.8, 10.0.0.7, 10.0.0.5")));
    }

    @Test
    void spoofedLeftValueIsIgnoredWhenRightmostUntrustedIsClient() {
        assertEquals("203.0.113.9",
                resolver("10.0.0.1")
                        .resolveClientIp(request("10.0.0.1", "1.2.3.4, 203.0.113.9")));
    }

    @Test
    void malformedForwardedHeaderFallsBackToRemoteAddr() {
        ClientIpResolver resolver = resolver("10.0.0.1");
        assertEquals("10.0.0.1", resolver.resolveClientIp(request("10.0.0.1", "not-an-ip")));
        assertEquals("10.0.0.1", resolver.resolveClientIp(request("10.0.0.1", "1.2.3.4, 300.1.1.1")));
    }

    @Test
    void emptyForwardedSegmentFallsBackToRemoteAddr() {
        assertEquals("10.0.0.1",
                resolver("10.0.0.0/8")
                        .resolveClientIp(request("10.0.0.1", "1.2.3.4, , 10.0.0.5")));
    }

    @Test
    void allForwardedEntriesTrustedFallsBackToRemoteAddr() {
        assertEquals("10.0.0.1",
                resolver("10.0.0.0/8")
                        .resolveClientIp(request("10.0.0.1", "10.0.0.5, 10.0.0.9")));
    }

    @Test
    void ipv4CidrMatchesTrustedProxy() {
        assertEquals("203.0.113.7",
                resolver("172.16.0.0/12")
                        .resolveClientIp(request("172.16.5.9", "203.0.113.7")));
    }

    @Test
    void ipv6CidrMatchesTrustedProxy() {
        assertEquals("203.0.113.8",
                resolver("fd00::/8")
                        .resolveClientIp(request("fd12::1", "203.0.113.8")));
    }

    @Test
    void ipv4MappedIpv6MatchesIpv4Cidr() {
        assertEquals("203.0.113.9",
                resolver("172.16.0.0/12")
                        .resolveClientIp(request("::ffff:172.16.5.9", "203.0.113.9")));
    }

    @Test
    void ipv6EquivalentFormsMatchTrustedAddress() {
        ClientIpResolver resolver = resolver("::1");
        assertEquals("203.0.113.10",
                resolver.resolveClientIp(request("::1", "203.0.113.10")));
        assertEquals("203.0.113.11",
                resolver.resolveClientIp(request("0:0:0:0:0:0:0:1", "203.0.113.11")));
    }

    @Test
    void ipv4OutsideCidrIsNotTrusted() {
        assertEquals("172.32.0.1",
                resolver("172.16.0.0/12")
                        .resolveClientIp(request("172.32.0.1", "1.2.3.4")));
    }

    @Test
    void mappedIpv6RemoteAddrIsCanonicalizedOnFallbackPaths() {
        assertEquals("203.0.113.5",
                resolver("none").resolveClientIp(request("::ffff:203.0.113.5", "9.9.9.9")));
        assertEquals("203.0.113.5",
                resolver("10.0.0.1").resolveClientIp(request("::ffff:203.0.113.5", "1.2.3.4")));
        assertEquals("172.16.5.9",
                resolver("172.16.0.0/12").resolveClientIp(request("::ffff:172.16.5.9", "not-an-ip")));
    }

    @Test
    void nonCanonicalIpv6RemoteAddrIsCanonicalized() {
        assertEquals("2001:db8::1",
                resolver("10.0.0.1").resolveClientIp(request("2001:0DB8:0:0:0:0:0:1", null)));
    }

    @Test
    void customTrustedProxyHeaderIsUsedInsteadOfForwardedFor() {
        PasswordResetProperties properties = new PasswordResetProperties();
        properties.setTrustedProxies("10.0.0.1");
        properties.setTrustedProxyHeader("X-Real-IP");
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setRemoteAddr("10.0.0.1");
        request.addHeader("X-Forwarded-For", "9.9.9.9");
        request.addHeader("X-Real-IP", "203.0.113.20");

        assertEquals("203.0.113.20", new ClientIpResolver(properties).resolveClientIp(request));
    }

    @Test
    void negativeOrOversizedIpv6CidrIsIgnored() {
        assertEquals("fd00::1",
                resolver("fd00::/-1,fd00::/129,fd00::/abc")
                        .resolveClientIp(request("fd00::1", "9.9.9.9")));
    }
}
