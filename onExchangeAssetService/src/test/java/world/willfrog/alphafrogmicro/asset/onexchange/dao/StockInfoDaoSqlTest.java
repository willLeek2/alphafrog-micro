package world.willfrog.alphafrogmicro.asset.onexchange.dao;

import org.apache.ibatis.annotations.Select;
import org.junit.Test;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.stock.StockInfoDao;

import java.lang.reflect.Method;
import java.util.Locale;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * 按代码查询的防回归测试：
 * 详情/标识查询必须是大小写不敏感的精确匹配（旧缺陷 4.1）；
 * 用户检索用的代码片段查询保留旧 SQL 的 LIKE 模糊命中。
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

    @Test
    public void searchStockInfoByTsCodeLike_usesLikeOnTsCode() throws Exception {
        Method method = StockInfoDao.class.getMethod(
                "searchStockInfoByTsCodeLike", String.class, int.class, int.class);
        Select select = method.getAnnotation(Select.class);

        String sql = String.join(" ", select.value());
        String upperSql = sql.toUpperCase(Locale.ROOT);

        assertTrue("代码片段检索必须是 LIKE 模糊匹配: " + sql, upperSql.contains("LIKE CONCAT('%'"));
        assertFalse("代码片段检索不能退回大小写不敏感精确匹配: " + sql,
                upperSql.contains("UPPER(TS_CODE) = UPPER("));
    }

    @Test
    public void getEarliestPositiveDelistDate_usesMinPositiveCaseInsensitiveMatch() throws Exception {
        Method method = StockInfoDao.class.getMethod("getEarliestPositiveDelistDate", String.class);
        Select select = method.getAnnotation(Select.class);

        String sql = String.join(" ", select.value());
        String upperSql = sql.toUpperCase(Locale.ROOT);

        assertTrue("必须取最早正值: " + sql, upperSql.contains("MIN(DELIST_DATE)"));
        assertTrue("必须排除空值: " + sql, upperSql.contains("DELIST_DATE IS NOT NULL"));
        assertTrue("必须排除非正值: " + sql, sql.contains("delist_date > 0"));
        assertTrue("必须大小写不敏感精确匹配: " + sql, sql.contains("UPPER(ts_code) = UPPER("));
        assertFalse("专用退市日查询不允许模糊匹配: " + sql, upperSql.contains("LIKE"));
    }
}
