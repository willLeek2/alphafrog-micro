package world.willfrog.alphafrogmicro.market.persistence.tiingo;

/**
 * 兼容旧包名。新代码请直接使用 {@link world.willfrog.alphafrogmicro.common.tiingo.TiingoTsCodeNormalizer}。
 */
public final class TiingoTsCodeNormalizer {

    public static final String SUFFIX_US = world.willfrog.alphafrogmicro.common.tiingo.TiingoTsCodeNormalizer.SUFFIX_US;
    public static final String SUFFIX_FX = world.willfrog.alphafrogmicro.common.tiingo.TiingoTsCodeNormalizer.SUFFIX_FX;
    public static final String SUFFIX_CRYPTO = world.willfrog.alphafrogmicro.common.tiingo.TiingoTsCodeNormalizer.SUFFIX_CRYPTO;

    private TiingoTsCodeNormalizer() {
    }

    public static String normalizeUsEquity(String raw) {
        return world.willfrog.alphafrogmicro.common.tiingo.TiingoTsCodeNormalizer.normalizeUsEquity(raw);
    }

    public static String toTiingoUsTicker(String tsCode) {
        return world.willfrog.alphafrogmicro.common.tiingo.TiingoTsCodeNormalizer.toTiingoUsTicker(tsCode);
    }

    public static String normalizeFx(String raw) {
        return world.willfrog.alphafrogmicro.common.tiingo.TiingoTsCodeNormalizer.normalizeFx(raw);
    }

    public static String toTiingoFxTicker(String tsCode) {
        return world.willfrog.alphafrogmicro.common.tiingo.TiingoTsCodeNormalizer.toTiingoFxTicker(tsCode);
    }

    public static String normalizeCrypto(String raw) {
        return world.willfrog.alphafrogmicro.common.tiingo.TiingoTsCodeNormalizer.normalizeCrypto(raw);
    }

    public static String toTiingoCryptoTicker(String tsCode) {
        return world.willfrog.alphafrogmicro.common.tiingo.TiingoTsCodeNormalizer.toTiingoCryptoTicker(tsCode);
    }

    public static String toNewsTickerToken(String raw) {
        return world.willfrog.alphafrogmicro.common.tiingo.TiingoTsCodeNormalizer.toNewsTickerToken(raw);
    }

    public static boolean isUsSuffix(String tsCode) {
        return world.willfrog.alphafrogmicro.common.tiingo.TiingoTsCodeNormalizer.isUsSuffix(tsCode);
    }

    public static boolean isFxSuffix(String tsCode) {
        return world.willfrog.alphafrogmicro.common.tiingo.TiingoTsCodeNormalizer.isFxSuffix(tsCode);
    }

    public static boolean isCryptoSuffix(String tsCode) {
        return world.willfrog.alphafrogmicro.common.tiingo.TiingoTsCodeNormalizer.isCryptoSuffix(tsCode);
    }

    public static boolean looksLikeUsEquitySymbol(String raw) {
        return world.willfrog.alphafrogmicro.common.tiingo.TiingoTsCodeNormalizer.looksLikeUsEquitySymbol(raw);
    }
}
