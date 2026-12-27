package com.mcphub.redis;

import com.mcphub.core.ToolUserException;

/**
 * 回复超过连接层读取上限、被中止。是使用者错误；需要的地方（如 keyInfo 的预览、前置检查）可以单独识别后跳过。
 */
public final class ReadLimitExceededException extends ToolUserException {

    /**
     * 创建异常。
     *
     * @param message 返回给调用方的提示
     */
    public ReadLimitExceededException(String message) {
        super(message);
    }
}
