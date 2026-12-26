package world.willfrog.alphafrogmicro.portfolioservice.controller;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import world.willfrog.alphafrogmicro.portfolioservice.dto.PageResult;
import world.willfrog.alphafrogmicro.portfolioservice.dto.ResultSnapshotResponse;
import world.willfrog.alphafrogmicro.portfolioservice.exception.ResultSnapshotException;
import world.willfrog.alphafrogmicro.portfolioservice.handler.GlobalExceptionHandler;
import world.willfrog.alphafrogmicro.portfolioservice.snapshot.CreateResultSnapshotCommand;
import world.willfrog.alphafrogmicro.portfolioservice.snapshot.ResultSnapshotService;

import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ResultSnapshotHttpTest {
    private ResultSnapshotService resultSnapshotService;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        resultSnapshotService = mock(ResultSnapshotService.class);
        mockMvc = MockMvcBuilders.standaloneSetup(new ResultSnapshotController(resultSnapshotService))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    @Test
    void createPassesDateSiloAndIdempotencyKey() throws Exception {
        when(resultSnapshotService.create(any(CreateResultSnapshotCommand.class)))
                .thenReturn(ResultSnapshotResponse.builder().id(8L).resultNo("R-1").build());

        mockMvc.perform(post("/api/portfolios/22/result-snapshots")
                        .header("X-User-Id", "user-1")
                        .header("Idempotency-Key", "k-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"date\":\"2026-12-26\",\"silo\":\"MANUAL\",\"expectedContentSha256\":\""
                                + "a".repeat(64) + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.id").value(8));

        verify(resultSnapshotService).create(eq(new CreateResultSnapshotCommand(
                22L, "user-1", "2026-12-26", "MANUAL", "a".repeat(64), "k-1")));
    }

    @Test
    void listReturnsPage() throws Exception {
        when(resultSnapshotService.list(22L, "user-1", 1, 20))
                .thenReturn(PageResult.<ResultSnapshotResponse>builder()
                        .items(List.of(ResultSnapshotResponse.builder().id(8L).dataCutoffAt("2026-12-26").build()))
                        .total(1)
                        .page(1)
                        .size(20)
                        .build());

        mockMvc.perform(get("/api/portfolios/22/result-snapshots")
                        .header("X-User-Id", "user-1")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total").value(1))
                .andExpect(jsonPath("$.data.items[0].dataCutoffAt").value("2026-12-26"));
    }

    @Test
    void getHashMismatchReturnsBusinessError() throws Exception {
        when(resultSnapshotService.get(22L, "user-1", 8L))
                .thenThrow(ResultSnapshotException.hashMismatch());

        mockMvc.perform(get("/api/portfolios/22/result-snapshots/8")
                        .header("X-User-Id", "user-1")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(422))
                .andExpect(jsonPath("$.message").value("结果内容校验失败，无法打开"));
    }
}
