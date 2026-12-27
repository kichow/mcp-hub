package com.mcphub.nacos;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Nacos 只读查询接口，2.x 和 3.x 各有一个实现，路径和参数名不同。
 */
public interface NacosApi {

    /**
     * 模糊查询时 dataId 条件里的 _ 是否按字面匹配。Nacos 3.x 会转义；2.x 原样交给数据库的 LIKE，_ 匹配任意一个字符，
     * 平台也没法替它转义（Derby 没有默认的转义符，MySQL 又会把反斜杠当转义符）。
     *
     * @return 按字面匹配时为 true
     */
    default boolean likeUnderscoreLiteral() {
        return false;
    }

    /**
     * 分页列出配置，不含配置内容。
     *
     * @param dataIdLike dataId 模糊条件，null 表示不限
     * @param group      分组，null 表示不限
     * @param page       页码，从 1 开始
     * @param size       每页条数
     * @return 一页配置
     */
    PageResult<ConfigItem> listConfigs(String dataIdLike, String group, int page, int size);

    /**
     * 读取一个配置的原文（未脱敏），读取超过上限时截断。
     *
     * @param dataId dataId
     * @param group  分组
     * @return 配置原文，不存在时为空
     */
    Optional<ConfigContent> getConfig(String dataId, String group);

    /**
     * 分页列出一个分组下的服务。
     *
     * @param group 分组
     * @param page  页码，从 1 开始
     * @param size  每页条数
     * @return 一页服务
     */
    PageResult<ServiceItem> listServices(String group, int page, int size);

    /**
     * 列出服务的全部实例（含不健康、已下线的）。
     *
     * @param service 服务名
     * @param group   分组
     * @return 实例列表，元数据未脱敏
     */
    List<InstanceItem> listInstances(String service, String group);

    /**
     * 一页结果。
     *
     * @param items 本页条目
     * @param total 总条数
     * @param page  页码
     * @param size  每页条数
     * @param <T>   条目类型
     */
    record PageResult<T>(List<T> items, long total, int page, int size) {
    }

    /**
     * 配置列表里的一项。
     *
     * @param dataId     dataId
     * @param group      分组
     * @param type       配置类型，可为 null
     * @param updateTime 最后修改时间（ISO 格式），服务端不返回时为 null
     */
    record ConfigItem(String dataId, String group, String type, String updateTime) {
    }

    /**
     * 一个配置的内容。
     *
     * @param dataId        dataId
     * @param group         分组
     * @param type          配置类型，可为 null
     * @param content       配置内容
     * @param redactedCount 脱敏替换了几处，接口直接返回的原文为 0
     * @param truncated     内容是否被截断
     */
    record ConfigContent(String dataId, String group, String type, String content, int redactedCount,
                         boolean truncated) {
    }

    /**
     * 服务列表里的一项。
     *
     * @param name  服务名
     * @param group 分组
     */
    record ServiceItem(String name, String group) {
    }

    /**
     * 一个服务实例。
     *
     * @param ip        地址
     * @param port      端口
     * @param weight    权重
     * @param healthy   是否健康
     * @param enabled   是否上线
     * @param ephemeral 是否临时实例
     * @param cluster   集群名
     * @param metadata  元数据
     */
    record InstanceItem(String ip, int port, double weight, boolean healthy, boolean enabled, boolean ephemeral,
                        String cluster, Map<String, String> metadata) {
    }
}
