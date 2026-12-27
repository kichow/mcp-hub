package com.mcphub.core;

/**
 * 调用方使用不当（参数缺失、格式错误等），消息原样返回给客户端。
 */
public class ToolUserException extends RuntimeException {

    /**
     * 创建用户错误异常。
     *
     * @param message 返回给客户端的说明
     */
    public ToolUserException(String message) {
        super(message);
    }
}
