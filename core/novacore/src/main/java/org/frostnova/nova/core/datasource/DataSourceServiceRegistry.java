package org.frostnova.nova.core.datasource;

import org.frostnova.nova.core.plugin.datasource.DataSourceService;
import org.frostnova.nova.core.plugin.datasource.DataSourceServiceConfig;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 数据源服务注册表
 */
@Component
public class DataSourceServiceRegistry {
    private final Map<String, DataSourceService> serviceMap = new HashMap<>();

    @Autowired
    public DataSourceServiceRegistry(List<DataSourceService> services) {
        for (DataSourceService service : services) {
            DataSourceServiceConfig annotation = service.getClass().getAnnotation(DataSourceServiceConfig.class);
            if (annotation != null) {
                serviceMap.put(annotation.name(), service);
            }
        }
    }

    /**
     * 获取指定直播平台的数据源服务
     * @param platform 直播平台名称
     * @return 数据源服务
     */
    public Optional<DataSourceService> getDataSourceService(String platform) {
        return Optional.ofNullable(serviceMap.get(platform));
    }

    /**
     * 已注册数据源服务的直播平台名称
     * <p>
     * 这就是「这台实例认得哪些平台」的答案：能查到主播信息、能被写进推送配置的正是它们。
     * 排过序返回，界面上的先后不随 Bean 的加载次序变化。
     * @return 平台名称清单
     */
    public List<String> platforms() {
        return serviceMap.keySet().stream().sorted().toList();
    }
}
