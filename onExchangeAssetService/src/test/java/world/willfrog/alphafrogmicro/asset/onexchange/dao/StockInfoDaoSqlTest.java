package world.willfrog.alphafrogmicro.asset.onexchange.dao;

import org.apache.ibatis.annotations.Select;
import org.junit.Test;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.stock.StockInfoDao;

import java.lang.reflect.Method;
import java.util.Locale;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * 按代码查询的防回归测试：必须是大小写不敏感的精确匹配，
 * 不能退回按代码片段模糊匹配（旧缺陷 4.1）。
 */
public class StockInfoDaoSqlTest {

    @Test
    public void getStockInfoByTsCode_usesCaseInsensitiveExactMatch() throws Exception {
        Method method = StockInfoDao.class.getMethod("getStockInfoByTsCode", String.class, int.class, int.class);
        Select select = method.getAnnotation(Select.class);

        String sql = String.join(" ", select.value());

        assertTrue("缺少大小写不敏感精确匹配条件: " + sql, sql.contains("UPPER(ts_code) = UPPER("));
        assertFalse("按代码查询不允许模糊匹配: " + sql, sql.toUpperCase(Locale.ROOT).contains("LIKE"));
    }
}
