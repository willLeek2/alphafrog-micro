package world.willfrog.alphafrogmicro.market.persistence.tiingo;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class TiingoTsCodeNormalizerTest {

    @Test
    public void normalizesShareClassDotToHyphen() {
        assertEquals("BRK-A.US", TiingoTsCodeNormalizer.normalizeUsEquity("BRK.A"));
        assertEquals("BRK-A.US", TiingoTsCodeNormalizer.normalizeUsEquity("brk.a.us"));
        assertEquals("BRK-A.US", TiingoTsCodeNormalizer.normalizeUsEquity("BRK-A.US"));
        assertEquals("AAPL.US", TiingoTsCodeNormalizer.normalizeUsEquity("aapl"));
        assertEquals("BRK-A", TiingoTsCodeNormalizer.toTiingoUsTicker("BRK.A.US"));
    }

    @Test
    public void normalizesFxAndCrypto() {
        assertEquals("USDCNY.FX", TiingoTsCodeNormalizer.normalizeFx("usdcny"));
        assertEquals("usdcny", TiingoTsCodeNormalizer.toTiingoFxTicker("USDCNY.FX"));
        assertEquals("BTCUSD.CRYPTO", TiingoTsCodeNormalizer.normalizeCrypto("btcusd"));
        assertEquals("btcusd", TiingoTsCodeNormalizer.toTiingoCryptoTicker("BTCUSD.CRYPTO"));
        assertTrue(TiingoTsCodeNormalizer.isFxSuffix("USDCNY.FX"));
        assertTrue(TiingoTsCodeNormalizer.isCryptoSuffix("ETHUSD.CRYPTO"));
    }

    @Test
    public void newsTickerTokenUppercasesAndKeepsHyphen() {
        assertEquals("BRK-A", TiingoTsCodeNormalizer.toNewsTickerToken("BRK.A.US"));
        assertEquals("AAPL", TiingoTsCodeNormalizer.toNewsTickerToken("aapl.us"));
    }
}
