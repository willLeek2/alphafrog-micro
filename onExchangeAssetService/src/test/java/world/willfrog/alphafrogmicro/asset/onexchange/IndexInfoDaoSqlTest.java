package world.willfrog.alphafrogmicro.asset.onexchange;

import org.apache.ibatis.annotations.Select;
import org.junit.Test;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.index.IndexInfoDao;

import java.lang.reflect.Method;
import java.util.Locale;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * 需求 09 缺陷 1 的 DAO 反射检查：
 * 按指数代码查询必须是大小写不敏感的精确匹配，不能再是 LIKE 模糊匹配。
 */
public class IndexInfoDaoSqlTest {

    @Test
    public void getIndexInfoByTsCode_usesCaseInsensitiveExactMatchWithoutLike() throws Exception {
        Method method = IndexInfoDao.class.getMethod(
                "getIndexInfoByTsCode", String.class, int.class, int.class);
        Select select = method.getAnnotation(Select.class);
        assertTrue("getIndexInfoByTsCode 必须有 @Select 注解", select != null);

        String sql = String.join(" ", select.value()).toLowerCase(Locale.ROOT);

        assertTrue("按代码查询必须使用 UPPER(ts_code) = UPPER(...) 精确匹配，实际 SQL: " + sql,
                sql.contains("upper(ts_code) = upper("));
        assertFalse("按代码查询不能再包含 LIKE 模糊匹配，实际 SQL: " + sql,
                sql.contains("like"));
    }
}
