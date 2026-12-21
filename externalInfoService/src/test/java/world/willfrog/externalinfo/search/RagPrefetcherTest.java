package world.willfrog.externalinfo.search;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagSearchRequest;
import world.willfrog.alphafrogmicro.externalinfo.idl.RagSearchResponse;
import world.willfrog.externalinfo.retrieval.RagSearchServiceImpl;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class RagPrefetcherTest {

    @Test
    void prefetchShouldPassDocTypesAndKeepTopKThree() {
        RagSearchServiceImpl ragSearchService = mock(RagSearchServiceImpl.class);
        when(ragSearchService.ragSearch(any(RagSearchRequest.class)))
                .thenReturn(RagSearchResponse.newBuilder().build());
        RagPrefetcher prefetcher = new RagPrefetcher(ragSearchService);

        RagPrefetcher.RagPrefetchResult result = prefetcher.prefetch(
                "茅台年报", "finance", "standard", List.of("announcement", "research_report"));

        assertFalse(result.used());
        ArgumentCaptor<RagSearchRequest> captor = ArgumentCaptor.forClass(RagSearchRequest.class);
        verify(ragSearchService).ragSearch(captor.capture());
        RagSearchRequest request = captor.getValue();
        assertEquals("茅台年报", request.getQueryText());
        assertEquals(3, request.getTopK());
        assertEquals(List.of("announcement", "research_report"), request.getDocTypesList());
    }

    @Test
    void prefetchShouldSkipQdrantWhenDocTypesEmpty() {
        RagSearchServiceImpl ragSearchService = mock(RagSearchServiceImpl.class);
        RagPrefetcher prefetcher = new RagPrefetcher(ragSearchService);

        RagPrefetcher.RagPrefetchResult result = prefetcher.prefetch(
                "茅台年报", "finance", "standard", List.of());

        assertFalse(result.used());
        verifyNoInteractions(ragSearchService);
    }

    @Test
    void prefetchShouldSkipWhenOnlyBlankDocTypesProvided() {
        RagSearchServiceImpl ragSearchService = mock(RagSearchServiceImpl.class);
        RagPrefetcher prefetcher = new RagPrefetcher(ragSearchService);

        RagPrefetcher.RagPrefetchResult result = prefetcher.prefetch(
                "茅台年报", "finance", "standard", List.of(" ", ""));

        assertFalse(result.used());
        verifyNoInteractions(ragSearchService);
    }

    @Test
    void legacyPrefetchWithoutDocTypesShouldStillQuery() {
        RagSearchServiceImpl ragSearchService = mock(RagSearchServiceImpl.class);
        when(ragSearchService.ragSearch(any(RagSearchRequest.class)))
                .thenReturn(RagSearchResponse.newBuilder().build());
        RagPrefetcher prefetcher = new RagPrefetcher(ragSearchService);

        RagPrefetcher.RagPrefetchResult result = prefetcher.prefetch("茅台年报", "finance");

        assertFalse(result.used());
        ArgumentCaptor<RagSearchRequest> captor = ArgumentCaptor.forClass(RagSearchRequest.class);
        verify(ragSearchService).ragSearch(captor.capture());
        assertTrue(captor.getValue().getDocTypesList().isEmpty());
        assertEquals(3, captor.getValue().getTopK());
    }
}
