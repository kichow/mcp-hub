package com.mcphub.redis;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * 白名单里一条命令的描述：回复形态、执行前检查、key 位置、选项和集群限制都在这里，护栏和句柄只读它。
 *
 * @param name        发给 Redis 的大写命令名，带子命令时是 "MEMORY USAGE" 的形式
 * @param shape       回复形态
 * @param sizeCheck   执行前的大小检查
 * @param firstKey    第一个 key 在参数里的位置，-1 表示没有 key
 * @param lastKey     最后一个 key 的位置，{@link #ALL} 表示一直到最后一个参数
 * @param optionsFrom 选项从第几个参数开始，-1 表示没有选项
 * @param options     允许的选项关键字（大写）
 * @param singleNode  没有 key、集群模式下只会发到一个节点的统计类命令
 * @param minArgs     带子命令时参数个数下限（含子命令本身），单词命令不限时为 0
 * @param maxArgs     带子命令时参数个数上限，单词命令不限时为 {@link Integer#MAX_VALUE}
 * @param readSize    执行前估算读入字节数的方式
 * @param serverText  INFO 这类服务端文本，只受返回总量约束，不按单字段长度截断
 */
public record CommandSpec(String name, ReplyShape shape, SizeCheck sizeCheck, int firstKey, int lastKey,
                          int optionsFrom, Set<String> options, boolean singleNode, int minArgs, int maxArgs,
                          ReadSize readSize, boolean serverText) {

    /** lastKey 取这个值时表示从 firstKey 起的所有参数都是 key。 */
    public static final int ALL = Integer.MAX_VALUE;

    /**
     * 本次调用里作为 key 的参数位置，集群路由和二进制 key 解码都按它处理。
     *
     * @param argCount 参数个数
     * @return key 的位置，按顺序
     */
    public List<Integer> keyIndexes(int argCount) {
        List<Integer> out = new ArrayList<>();
        if (firstKey < 0) {
            return out;
        }
        int last = Math.min(lastKey, argCount - 1);
        for (int i = firstKey; i <= last; i++) {
            out.add(i);
        }
        return out;
    }

    /**
     * 换一种回复形态，其余不变。
     *
     * @param s 新的回复形态
     * @return 新描述
     */
    public CommandSpec withShape(ReplyShape s) {
        return new CommandSpec(name, s, sizeCheck, firstKey, lastKey, optionsFrom, options, singleNode, minArgs,
                maxArgs, readSize, serverText);
    }

    /**
     * 换一种大小检查方式，其余不变。
     *
     * @param c 新的检查方式
     * @return 新描述
     */
    public CommandSpec withSizeCheck(SizeCheck c) {
        return new CommandSpec(name, shape, c, firstKey, lastKey, optionsFrom, options, singleNode, minArgs, maxArgs,
                readSize, serverText);
    }
}
