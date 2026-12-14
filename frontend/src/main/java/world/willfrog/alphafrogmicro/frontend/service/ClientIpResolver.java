package world.willfrog.alphafrogmicro.frontend.service;

import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import world.willfrog.alphafrogmicro.frontend.config.PasswordResetProperties;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 来源 IP 解析器。
 * <p>
 * 仅当 TCP 对端地址命中可信代理列表时才采信转发头，并按从右往左的顺序跳过可信代理，
 * 取第一个不可信地址作为客户端来源 IP。地址只按字面量解析，不做 DNS 查询。
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class ClientIpResolver {

    private static final String DEFAULT_FORWARDED_HEADER = "X-Forwarded-For";

    private final PasswordResetProperties properties;

    public String resolveClientIp(HttpServletRequest request) {
        if (request == null) {
            return null;
        }
        String remoteAddr = request.getRemoteAddr();
        if (!StringUtils.hasText(remoteAddr)) {
            return remoteAddr;
        }
        IpAddress remote = parseIp(remoteAddr);
        String remoteCanonical = remote != null ? remote.canonical : remoteAddr;
        List<IpRange> trustedRanges = parseTrustedRanges(properties.getTrustedProxies());
        if (trustedRanges.isEmpty()) {
            return remoteCanonical;
        }
        if (remote == null || !matchesAny(remote, trustedRanges)) {
            return remoteCanonical;
        }
        String headerName = properties.getTrustedProxyHeader();
        if (!StringUtils.hasText(headerName)) {
            headerName = DEFAULT_FORWARDED_HEADER;
        }
        String forwarded = request.getHeader(headerName.trim());
        if (!StringUtils.hasText(forwarded)) {
            return remoteCanonical;
        }
        String[] parts = forwarded.split(",", -1);
        for (int i = parts.length - 1; i >= 0; i--) {
            String candidateText = parts[i].trim();
            if (candidateText.isEmpty()) {
                return remoteCanonical;
            }
            IpAddress candidate = parseIp(candidateText);
            if (candidate == null) {
                return remoteCanonical;
            }
            if (matchesAny(candidate, trustedRanges)) {
                continue;
            }
            return candidate.canonical;
        }
        return remoteCanonical;
    }

    private List<IpRange> parseTrustedRanges(String configured) {
        if (!StringUtils.hasText(configured)) {
            return Collections.emptyList();
        }
        String trimmed = configured.trim();
        if ("none".equalsIgnoreCase(trimmed)) {
            return Collections.emptyList();
        }
        String[] items = trimmed.split(",");
        List<IpRange> ranges = new ArrayList<>();
        for (String rawItem : items) {
            String item = rawItem.trim();
            if (item.isEmpty() || "none".equalsIgnoreCase(item)) {
                continue;
            }
            IpRange range = parseRange(item);
            if (range != null) {
                ranges.add(range);
            } else {
                log.warn("Ignoring invalid trusted proxy entry: {}", item);
            }
        }
        return ranges;
    }

    private static boolean matchesAny(IpAddress address, List<IpRange> ranges) {
        for (IpRange range : ranges) {
            if (range.matches(address.bytes)) {
                return true;
            }
        }
        return false;
    }

    private static IpRange parseRange(String entry) {
        String addressPart = entry;
        String prefixPart = null;
        int slash = entry.indexOf('/');
        if (slash >= 0) {
            if (entry.indexOf('/', slash + 1) >= 0) {
                return null;
            }
            addressPart = entry.substring(0, slash).trim();
            prefixPart = entry.substring(slash + 1).trim();
        }
        IpAddress address = parseIp(addressPart);
        if (address == null) {
            return null;
        }
        boolean rawIpv6 = address.rawIpv6 != null;
        int prefixBits;
        if (prefixPart == null) {
            prefixBits = rawIpv6 ? 128 : 32;
        } else {
            if (prefixPart.isEmpty()) {
                return null;
            }
            for (int i = 0; i < prefixPart.length(); i++) {
                if (!Character.isDigit(prefixPart.charAt(i))) {
                    return null;
                }
            }
            try {
                prefixBits = Integer.parseInt(prefixPart);
            } catch (NumberFormatException e) {
                return null;
            }
            int maxBits = rawIpv6 ? 128 : 32;
            if (prefixBits < 0 || prefixBits > maxBits) {
                return null;
            }
        }
        if (address.ipv4Mapped) {
            if (prefixBits >= 96) {
                return new IpRange(address.bytes, prefixBits - 96);
            }
            return new IpRange(address.rawIpv6, prefixBits);
        }
        return new IpRange(address.bytes, prefixBits);
    }

    private static IpAddress parseIp(String raw) {
        if (raw == null) {
            return null;
        }
        String text = raw.trim();
        if (text.isEmpty()) {
            return null;
        }
        if (text.indexOf(':') >= 0) {
            byte[] bytes16 = parseIpv6(text);
            if (bytes16 == null) {
                return null;
            }
            boolean mapped = true;
            for (int i = 0; i < 10; i++) {
                if (bytes16[i] != 0) {
                    mapped = false;
                    break;
                }
            }
            mapped = mapped && bytes16[10] == (byte) 0xff && bytes16[11] == (byte) 0xff;
            if (mapped) {
                byte[] bytes4 = new byte[4];
                System.arraycopy(bytes16, 12, bytes4, 0, 4);
                return new IpAddress(bytes4, formatIpv4(bytes4), bytes16, true);
            }
            return new IpAddress(bytes16, formatIpv6(bytes16), bytes16, false);
        }
        byte[] bytes4 = parseIpv4(text);
        if (bytes4 == null) {
            return null;
        }
        return new IpAddress(bytes4, formatIpv4(bytes4), null, false);
    }

    private static byte[] parseIpv4(String text) {
        String[] parts = text.split("\\.", -1);
        if (parts.length != 4) {
            return null;
        }
        byte[] result = new byte[4];
        for (int i = 0; i < 4; i++) {
            String part = parts[i];
            if (part.isEmpty() || part.length() > 3) {
                return null;
            }
            if (part.length() > 1 && part.charAt(0) == '0') {
                return null;
            }
            for (int j = 0; j < part.length(); j++) {
                char c = part.charAt(j);
                if (c < '0' || c > '9') {
                    return null;
                }
            }
            int value = Integer.parseInt(part);
            if (value > 255) {
                return null;
            }
            result[i] = (byte) value;
        }
        return result;
    }

    private static byte[] parseIpv6(String text) {
        if (text.isEmpty() || text.indexOf('%') >= 0) {
            return null;
        }
        int doubleColon = text.indexOf("::");
        if (doubleColon >= 0 && text.indexOf("::", doubleColon + 2) >= 0) {
            return null;
        }
        List<Integer> groups = new ArrayList<>(8);
        if (doubleColon < 0) {
            if (!parseIpv6Part(text, groups, true) || groups.size() != 8) {
                return null;
            }
        } else {
            String leftPart = text.substring(0, doubleColon);
            String rightPart = text.substring(doubleColon + 2);
            List<Integer> left = new ArrayList<>(8);
            List<Integer> right = new ArrayList<>(8);
            if (!parseIpv6Part(leftPart, left, false) || !parseIpv6Part(rightPart, right, true)) {
                return null;
            }
            if (left.size() + right.size() > 7) {
                return null;
            }
            int zeroGroups = 8 - left.size() - right.size();
            groups.addAll(left);
            for (int i = 0; i < zeroGroups; i++) {
                groups.add(0);
            }
            groups.addAll(right);
        }
        if (groups.size() != 8) {
            return null;
        }
        byte[] bytes = new byte[16];
        for (int i = 0; i < 8; i++) {
            int group = groups.get(i);
            bytes[i * 2] = (byte) ((group >> 8) & 0xff);
            bytes[i * 2 + 1] = (byte) (group & 0xff);
        }
        return bytes;
    }

    private static boolean parseIpv6Part(String part, List<Integer> out, boolean allowIpv4AtEnd) {
        if (part.isEmpty()) {
            return true;
        }
        String[] tokens = part.split(":", -1);
        for (int i = 0; i < tokens.length; i++) {
            String token = tokens[i];
            if (token.isEmpty()) {
                return false;
            }
            if (token.indexOf('.') >= 0) {
                if (!allowIpv4AtEnd || i != tokens.length - 1) {
                    return false;
                }
                byte[] ipv4 = parseIpv4(token);
                if (ipv4 == null) {
                    return false;
                }
                out.add(((ipv4[0] & 0xff) << 8) | (ipv4[1] & 0xff));
                out.add(((ipv4[2] & 0xff) << 8) | (ipv4[3] & 0xff));
            } else {
                if (token.length() > 4) {
                    return false;
                }
                for (int j = 0; j < token.length(); j++) {
                    char c = token.charAt(j);
                    boolean hex = (c >= '0' && c <= '9')
                            || (c >= 'a' && c <= 'f')
                            || (c >= 'A' && c <= 'F');
                    if (!hex) {
                        return false;
                    }
                }
                out.add(Integer.parseInt(token, 16));
            }
        }
        return true;
    }

    private static String formatIpv4(byte[] bytes) {
        return (bytes[0] & 0xff) + "." + (bytes[1] & 0xff) + "."
                + (bytes[2] & 0xff) + "." + (bytes[3] & 0xff);
    }

    private static String formatIpv6(byte[] bytes) {
        int[] groups = new int[8];
        for (int i = 0; i < 8; i++) {
            groups[i] = ((bytes[i * 2] & 0xff) << 8) | (bytes[i * 2 + 1] & 0xff);
        }
        int bestStart = -1;
        int bestLength = 0;
        int currentStart = -1;
        int currentLength = 0;
        for (int i = 0; i < 8; i++) {
            if (groups[i] == 0) {
                if (currentStart < 0) {
                    currentStart = i;
                    currentLength = 1;
                } else {
                    currentLength++;
                }
                if (currentLength > bestLength) {
                    bestStart = currentStart;
                    bestLength = currentLength;
                }
            } else {
                currentStart = -1;
                currentLength = 0;
            }
        }
        if (bestLength < 2) {
            bestStart = -1;
            bestLength = 0;
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 8; i++) {
            if (i == bestStart) {
                sb.append("::");
                i += bestLength - 1;
                continue;
            }
            if (sb.length() > 0 && sb.charAt(sb.length() - 1) != ':') {
                sb.append(':');
            }
            sb.append(Integer.toHexString(groups[i]));
        }
        return sb.toString();
    }

    private static final class IpAddress {
        private final byte[] bytes;
        private final String canonical;
        private final byte[] rawIpv6;
        private final boolean ipv4Mapped;

        private IpAddress(byte[] bytes, String canonical, byte[] rawIpv6, boolean ipv4Mapped) {
            this.bytes = bytes;
            this.canonical = canonical;
            this.rawIpv6 = rawIpv6;
            this.ipv4Mapped = ipv4Mapped;
        }
    }

    private static final class IpRange {
        private final byte[] network;
        private final int prefixBits;

        private IpRange(byte[] network, int prefixBits) {
            this.network = network;
            this.prefixBits = prefixBits;
        }

        private boolean matches(byte[] candidate) {
            byte[] target = candidate;
            if (target.length != network.length) {
                if (network.length == 16 && target.length == 4) {
                    byte[] mapped = new byte[16];
                    mapped[10] = (byte) 0xff;
                    mapped[11] = (byte) 0xff;
                    System.arraycopy(target, 0, mapped, 12, 4);
                    target = mapped;
                } else {
                    return false;
                }
            }
            int fullBytes = prefixBits / 8;
            int remainingBits = prefixBits % 8;
            for (int i = 0; i < fullBytes; i++) {
                if (target[i] != network[i]) {
                    return false;
                }
            }
            if (remainingBits > 0) {
                int mask = (0xff << (8 - remainingBits)) & 0xff;
                if ((target[fullBytes] & mask) != (network[fullBytes] & mask)) {
                    return false;
                }
            }
            return true;
        }
    }
}
