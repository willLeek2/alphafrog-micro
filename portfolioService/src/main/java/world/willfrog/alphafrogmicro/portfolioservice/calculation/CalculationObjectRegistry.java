package world.willfrog.alphafrogmicro.portfolioservice.calculation;

import java.util.Collection;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * 按对象类别找到提供者。未知类别拒绝；预留类别返回未支持。
 */
public class CalculationObjectRegistry {
    private final Map<CalculationObjectType, CalculationObjectProvider> providers =
            new EnumMap<>(CalculationObjectType.class);

    public CalculationObjectRegistry(Collection<CalculationObjectProvider> registered) {
        if (registered == null) {
            return;
        }
        for (CalculationObjectProvider provider : registered) {
            CalculationObjectType type = provider.objectType();
            if (type.isReserved()) {
                throw new IllegalStateException("预留对象类别不能登记提供者: " + type.name());
            }
            CalculationObjectProvider existing = providers.putIfAbsent(type, provider);
            if (existing != null) {
                throw new IllegalStateException("对象类别重复登记: " + type.name());
            }
        }
    }

    public CalculationObjectProvider resolve(String objectType) {
        return resolve(CalculationObjectType.parse(objectType));
    }

    public CalculationObjectProvider resolve(CalculationObjectType objectType) {
        if (objectType == null) {
            throw new InvalidCalculationRequestException("objectType 不能为空");
        }
        if (objectType.isReserved()) {
            throw new UnsupportedCalculationObjectException(objectType);
        }
        CalculationObjectProvider provider = providers.get(objectType);
        if (provider == null) {
            throw new InvalidCalculationRequestException("objectType 不支持: " + objectType.name());
        }
        return provider;
    }

    public DescribeFieldsResponse describeFields(DescribeFieldsRequest request) {
        if (request == null) {
            throw new InvalidCalculationRequestException("objectType 不能为空");
        }
        return resolve(request.getObjectType()).describeFields(request);
    }

    public FetchSeriesResponse fetchSeries(FetchSeriesRequest request) {
        if (request == null) {
            throw new InvalidCalculationRequestException("objectType 不能为空");
        }
        return resolve(request.getObjectType()).fetchSeries(request);
    }

    public List<CalculationObjectType> registeredTypes() {
        return List.copyOf(providers.keySet());
    }
}
