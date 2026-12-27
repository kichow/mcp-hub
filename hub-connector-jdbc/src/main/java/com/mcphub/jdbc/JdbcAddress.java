package com.mcphub.jdbc;

import java.util.Map;
import java.util.regex.Pattern;

/**
 * 校验要拼进 JDBC 连接地址的主机和端口。驱动会把主机、端口里夹带的路径和查询串当成库名或连接参数，
 * 改写默认库、当前模式或安全参数，所以只接受普通的主机名、IP 和数字端口。提示不回显填写的值。
 */
public final class JdbcAddress {

    // 主机名或 IPv4（ASCII 字母、数字、点、连字符、下划线；容器名常带下划线），或带方括号的 IPv6
    private static final Pattern PLAIN_HOST = Pattern.compile("[A-Za-z0-9._-]+|\\[[0-9A-Fa-f:.]+]");

    // 1 到 5 位 ASCII 数字
    private static final Pattern PLAIN_PORT = Pattern.compile("[0-9]{1,5}");

    // 附加参数开头多写的 ?、& 和结尾多写的 &
    private static final Pattern SEPARATORS = Pattern.compile("^[?&]+|&+$");

    private JdbcAddress() {
    }

    /**
     * 取出并校验配置里的主机。
     *
     * @param config 数据源配置，读取 host
     * @return 去掉首尾空白的主机
     * @throws IllegalArgumentException 主机缺失或不是普通地址
     */
    public static String host(Map<String, String> config) {
        String host = config.get("host");
        // 主机是必填项
        if (host == null || host.isBlank()) {
            throw new IllegalArgumentException("缺少配置 host");
        }
        String trimmed = host.trim();
        if (!PLAIN_HOST.matcher(trimmed).matches()) {
            throw new IllegalArgumentException("主机只能是主机名、IPv4 地址或带方括号的 IPv6 地址");
        }
        return trimmed;
    }

    /**
     * 取出并校验配置里的端口，未填时用默认端口。
     *
     * @param config      数据源配置，读取 port
     * @param defaultPort 数据库的默认端口
     * @return 去掉首尾空白的端口
     * @throws IllegalArgumentException 端口不是数字
     */
    public static String port(Map<String, String> config, String defaultPort) {
        String port = config.get("port");
        // 未填时用默认端口
        String trimmed = port == null || port.isBlank() ? defaultPort : port.trim();
        if (!PLAIN_PORT.matcher(trimmed).matches()) {
            throw new IllegalArgumentException("端口只能是数字");
        }
        return trimmed;
    }

    /**
     * 取出使用者填写的附加连接参数，去掉两端空白和可能多写的 ?、&。方言把它拼在平台强制项之前。
     *
     * @param config 数据源配置，读取 jdbcParams
     * @return 附加参数；未填或去掉分隔符后为空时为 null
     */
    public static String extraParams(Map<String, String> config) {
        String extra = config.get("jdbcParams");
        // 未填时没有附加参数
        if (extra == null) {
            return null;
        }
        String trimmed = SEPARATORS.matcher(extra.trim()).replaceAll("");
        return trimmed.isEmpty() ? null : trimmed;
    }
}
