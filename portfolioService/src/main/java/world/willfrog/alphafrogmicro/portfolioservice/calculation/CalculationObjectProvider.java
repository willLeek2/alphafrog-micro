package world.willfrog.alphafrogmicro.portfolioservice.calculation;

/**
 * 计算对象提供者。说明字段与按决策时点取数分成两个方法，便于分开核对。
 */
public interface CalculationObjectProvider {
    CalculationObjectType objectType();

    DescribeFieldsResponse describeFields(DescribeFieldsRequest request);

    FetchSeriesResponse fetchSeries(FetchSeriesRequest request);
}
