package com.mcphub.redis;

import com.mcphub.core.ToolUserException;
import java.util.List;

/**
 * 集群 SCAN：依次扫描每个主节点，用 "节点编号:节点游标" 作为复合游标，全部扫完返回 "0"。
 */
public final class ClusterScanner {

    private final NodeScanner nodes;

    /**
     * 创建集群扫描器。
     *
     * @param nodes 节点访问方式
     */
    public ClusterScanner(NodeScanner nodes) {
        this.nodes = nodes;
    }

    /**
     * 单个节点上的操作，便于用假实现测试。
     */
    public interface NodeScanner {

        /**
         * 当前所有主节点的编号。
         *
         * @return 节点编号列表
         */
        List<String> masterIds();

        /**
         * 在指定节点上执行一次 SCAN。
         *
         * @param nodeId 节点编号
         * @param cursor 节点游标
         * @param match  MATCH 模式，可为 null
         * @param count  COUNT 值
         * @param type   TYPE 过滤，可为 null
         * @return 一页结果
         */
        ScanPage scan(String nodeId, String cursor, String match, long count, String type);
    }

    /**
     * 一页扫描结果。
     *
     * @param cursor 下一页游标，"0" 表示结束
     * @param keys   本页的 key
     */
    public record ScanPage(String cursor, List<String> keys) {
    }

    /**
     * 扫描一页。
     *
     * @param cursor 起始游标，"0" 表示从头开始
     * @param match  MATCH 模式，可为 null
     * @param count  COUNT 值
     * @param type   TYPE 过滤，可为 null
     * @return 一页结果，游标是复合游标
     */
    public ScanPage scan(String cursor, String match, long count, String type) {
        // 节点按编号排序，保证多次调用的顺序一致
        List<String> ids = nodes.masterIds().stream().sorted().toList();
        if (ids.isEmpty()) {
            return new ScanPage("0", List.of());
        }
        String nodeId;
        String nodeCursor;
        if ("0".equals(cursor)) {
            // 从第一个节点的起点开始
            nodeId = ids.getFirst();
            nodeCursor = "0";
        } else {
            int sep = cursor == null ? -1 : cursor.indexOf(':');
            if (sep <= 0 || sep == cursor.length() - 1) {
                throw new ToolUserException("游标无效，请原样传回上一次返回的游标");
            }
            nodeId = cursor.substring(0, sep);
            nodeCursor = cursor.substring(sep + 1);
            // 节点游标只能是无符号整数
            if (!nodeCursor.chars().allMatch(Character::isDigit) || !ids.contains(nodeId)) {
                throw new ToolUserException("游标无效，请原样传回上一次返回的游标");
            }
        }
        ScanPage page = nodes.scan(nodeId, nodeCursor, match, count, type);
        // 当前节点还没扫完，继续用它的游标
        if (!"0".equals(page.cursor())) {
            return new ScanPage(nodeId + ":" + page.cursor(), page.keys());
        }
        // 当前节点扫完，转到下一个节点；已经是最后一个则整体结束
        int next = ids.indexOf(nodeId) + 1;
        return new ScanPage(next < ids.size() ? ids.get(next) + ":0" : "0", page.keys());
    }
}
