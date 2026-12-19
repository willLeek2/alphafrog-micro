package world.willfrog.alphafrogmicro.portfolioservice.calculation;

import java.util.ArrayList;
import java.util.List;

/**
 * 行情标的的字段清单与取数入参校验。本类不连接资产服务，无行情行时返回空序列。
 */
public class CatalogMarketInstrumentProvider implements CalculationObjectProvider {
    @Override
    public CalculationObjectType objectType() {
        return CalculationObjectType.MARKET_INSTRUMENT;
    }

    @Override
    public DescribeFieldsResponse describeFields(DescribeFieldsRequest request) {
        CalculationRequestValidator.validateDescribe(request);
        return DescribeFieldsResponse.builder()
                .objectType(request.getObjectType())
                .providerVersion(MarketInstrumentFieldCatalog.PROVIDER_VERSION)
                .fields(MarketInstrumentFieldCatalog.fieldsFor(request.getSymbolType()))
                .build();
    }

    @Override
    public FetchSeriesResponse fetchSeries(FetchSeriesRequest request) {
        CalculationRequestValidator.validateFetch(request);
        String timezone = CalculationRequestValidator.resolveTimezone(
                request.getTimezone(), request.getSymbolType(), request.getObjectType(), request.getObjectId());
        List<FieldDescriptor> catalog = MarketInstrumentFieldCatalog.fieldsFor(request.getSymbolType());
        List<FieldSeries> series = new ArrayList<>();
        for (String fieldId : request.getFields()) {
            FieldDescriptor descriptor = catalog.stream()
                    .filter(item -> item.getFieldId().equals(fieldId))
                    .findFirst()
                    .orElseGet(() -> MarketInstrumentFieldCatalog.require(fieldId));
            series.add(FieldSeries.builder()
                    .fieldId(descriptor.getFieldId())
                    .valueType(descriptor.getValueType())
                    .unit(descriptor.getUnit())
                    .adjustmentBasis(descriptor.getAdjustmentBasis())
                    .hasAvailableTime(descriptor.getHasAvailableTime())
                    .items(List.of())
                    .build());
        }
        return FetchSeriesResponse.builder()
                .objectType(request.getObjectType())
                .objectId(request.getObjectId())
                .decisionTime(request.getDecisionTime())
                .timezone(timezone)
                .dataSnapshotId("")
                .dataSnapshotReason("数据快照服务尚未接入")
                .dataCutoffDate(null)
                .series(List.copyOf(series))
                .noDataReason("无数据")
                .build();
    }
}
