package world.willfrog.alphafrogmicro.asset.onexchange.query;

import org.junit.Test;
import world.willfrog.alphafrogmicro.asset.onexchange.meili.MeiliClientProvider;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.calendar.TradeCalendarDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.common.DataCompletenessDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.index.IndexDailyBasicDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.index.IndexInfoDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.index.IndexQuoteDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.index.IndexWeightDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.index.SwIndustryClassifyDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.index.SwIndustryMemberDao;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.index.SwIndustryClassify;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.index.SwIndustryMember;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 申万行业查询的领域逻辑测试：行业代码 + 层级路由、is_new 过滤与分页。
 */
public class IndexQueryServiceImplSwIndustryTest {

    private final SwIndustryMemberDao memberDao = mock(SwIndustryMemberDao.class);
    private final SwIndustryClassifyDao classifyDao = mock(SwIndustryClassifyDao.class);
    private final IndexQueryServiceImpl service = new IndexQueryServiceImpl(
            mock(IndexInfoDao.class),
            mock(IndexQuoteDao.class),
            mock(IndexDailyBasicDao.class),
            mock(IndexWeightDao.class),
            mock(TradeCalendarDao.class),
            mock(DataCompletenessDao.class),
            memberDao,
            classifyDao,
            mock(MeiliClientProvider.class));

    private SwIndustryMember member(String tsCode, String l1, String l2, String l3, String isNew) {
        SwIndustryMember member = new SwIndustryMember();
        member.setTsCode(tsCode);
        member.setName(tsCode + "名称");
        member.setL1Code(l1);
        member.setL1Name(l1 + "名称");
        member.setL2Code(l2);
        member.setL2Name(l2 + "名称");
        member.setL3Code(l3);
        member.setL3Name(l3 + "名称");
        member.setIsNew(isNew);
        member.setInDate(20240101L);
        return member;
    }

    @Test
    public void getSwIndustryMembers_industryCodeWithL2Level_usesL2DaoAndFiltersIsNew() {
        SwIndustryMember current = member("600000.SH", "801010", "801011", "80101101", "Y");
        SwIndustryMember old = member("600001.SH", "801010", "801011", "80101101", "N");
        when(memberDao.getByL2Code("801011")).thenReturn(List.of(current, old));

        List<SwIndustryMember> result = service.getSwIndustryMembers(
                null, "801011", "L2", "Y", 0, 0);

        assertEquals(1, result.size());
        assertEquals("600000.SH", result.get(0).getTsCode());
        verify(memberDao).getByL2Code("801011");
        verify(memberDao, never()).getByL1Code(org.mockito.ArgumentMatchers.anyString());
        verify(memberDao, never()).getByL3Code(org.mockito.ArgumentMatchers.anyString());
    }

    @Test
    public void getSwIndustryMembers_industryCodeWithL3Level_usesL3DaoAndReturnsAllWhenIsNewEmpty() {
        when(memberDao.getByL3Code("80101101"))
                .thenReturn(List.of(member("600000.SH", "801010", "801011", "80101101", "Y")));

        List<SwIndustryMember> result = service.getSwIndustryMembers(
                null, "80101101", "L3", null, 0, 0);

        assertEquals(1, result.size());
        verify(memberDao).getByL3Code("80101101");
        verify(memberDao, never()).getByL2Code(org.mockito.ArgumentMatchers.anyString());
    }

    @Test
    public void getSwIndustryMembers_tsCode_filtersIsNewAndAppliesPagination() {
        SwIndustryMember current1 = member("600000.SH", "801010", "801011", "80101101", "Y");
        SwIndustryMember current2 = member("600000.SH", "801020", "801021", "80102101", "Y");
        SwIndustryMember old = member("600000.SH", "801030", "801031", "80103101", "N");
        when(memberDao.getByTsCode("600000.SH")).thenReturn(List.of(current1, current2, old));

        List<SwIndustryMember> allCurrent = service.getSwIndustryMembers(
                "600000.SH", null, null, "Y", 0, 0);
        assertEquals(2, allCurrent.size());

        List<SwIndustryMember> page = service.getSwIndustryMembers(
                "600000.SH", null, null, "Y", 1, 1);
        assertEquals(1, page.size());
        assertEquals("801021", page.get(0).getL2Code());

        List<SwIndustryMember> oldOnly = service.getSwIndustryMembers(
                "600000.SH", null, null, "N", 0, 0);
        assertEquals(1, oldOnly.size());
        assertEquals("801031", oldOnly.get(0).getL2Code());

        verify(memberDao, org.mockito.Mockito.times(3)).getByTsCode("600000.SH");
    }

    @Test
    public void getStockSwIndustryInfo_mapsMemberLevelsToClassifyRows() {
        SwIndustryMember member = member("600000.SH", "801010", "801011", "80101101", "Y");
        when(memberDao.getByTsCode("600000.SH")).thenReturn(List.of(member));
        SwIndustryClassify l1 = classify("801010", "801011", "L1");
        SwIndustryClassify l2 = classify("801011", "801021", "L2");
        SwIndustryClassify l3 = classify("80101101", "801031", "L3");
        when(classifyDao.getBySrc("SW2021")).thenReturn(List.of(l1, l2, l3));
        when(classifyDao.getByLevelAndSrc("L2", "SW2021")).thenReturn(List.of(l2));

        List<IndexQueryService.StockSwIndustryInfo> result = service.getStockSwIndustryInfo(
                "600000.SH", null, null, 0, 0);

        assertEquals(3, result.size());
        assertEquals("L1", result.get(0).getLevel());
        assertEquals("801011", result.get(0).getIndustryCode());
        assertEquals("L3", result.get(2).getLevel());
        assertEquals("600000.SH", result.get(2).getTsCode());

        List<IndexQueryService.StockSwIndustryInfo> l2Only = service.getStockSwIndustryInfo(
                "600000.SH", null, "L2", 0, 0);
        assertEquals(1, l2Only.size());
        assertEquals("801021", l2Only.get(0).getIndustryCode());
        verify(classifyDao).getByLevelAndSrc("L2", "SW2021");
    }

    private SwIndustryClassify classify(String indexCode, String industryCode, String level) {
        SwIndustryClassify classify = new SwIndustryClassify();
        classify.setIndexCode(indexCode);
        classify.setIndustryCode(industryCode);
        classify.setIndustryName(industryCode + "行业");
        classify.setLevel(level);
        classify.setParentCode("parent");
        classify.setIsPub("1");
        classify.setSrc("SW2021");
        return classify;
    }
}
