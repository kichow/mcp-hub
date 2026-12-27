package com.mcphub.server.crypto;

import com.mcphub.server.store.DatasourceRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.stereotype.Component;

/**
 * 启动时把旧格式（无版本号、无关联数据）的数据源密文换成当前格式。
 * 选择启动迁移而不是「下次保存时再换」：没人再编辑的数据源也会尽快换掉，旧格式不长期留在库里；
 * 保存时始终写当前格式，所以两条路径最终一致。迁移失败只记日志，不影响启动（旧格式照样能读）。
 */
@Component
public class SecretFormatMigrator implements SmartInitializingSingleton {

    private static final Logger LOG = LoggerFactory.getLogger(SecretFormatMigrator.class);

    private final DatasourceRepository datasources;

    public SecretFormatMigrator(DatasourceRepository datasources) {
        this.datasources = datasources;
    }

    @Override
    public void afterSingletonsInstantiated() {
        migrate();
    }

    /**
     * 执行一次迁移，可重复执行。
     */
    public void migrate() {
        try {
            int n = datasources.migrateSecretFormat();
            if (n > 0) {
                LOG.info("已把 {} 个数据源的密文换成新格式", n);
            }
        } catch (RuntimeException e) {
            LOG.error("迁移数据源密文格式失败，旧格式仍可读取，下次启动重试", e);
        }
    }
}
