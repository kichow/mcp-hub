package com.mcphub.server.admin;

import com.mcphub.server.store.AdminRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Component;

/**
 * 启动时在没有任何带密码账号的情况下创建初始管理员（只有飞书申请人、没有密码账号时同样会创建）。
 */
@Component
public class AdminBootstrap implements ApplicationRunner {

    private static final Logger LOG = LoggerFactory.getLogger(AdminBootstrap.class);
    private final AdminRepository admins;
    private final String initialUser;
    private final String initialPassword;

    public AdminBootstrap(AdminRepository admins, @Value("${hub.admin.initial-user:}") String initialUser,
                          @Value("${hub.admin.initial-password:}") String initialPassword) {
        this.admins = admins;
        this.initialUser = initialUser;
        this.initialPassword = initialPassword;
    }

    @Override
    public void run(ApplicationArguments args) {
        // 已有带密码的账号则不再创建
        if (admins.countWithPassword() > 0) {
            return;
        }
        // 账号密码缺一不可，缺失时只警告，不阻止启动
        if (initialUser.isBlank() || initialPassword.isBlank()) {
            LOG.warn("没有带密码的账号且未设置 HUB_ADMIN_USER / HUB_ADMIN_PASSWORD，无法登录管理后台");
            return;
        }
        checkPassword(initialPassword);
        try {
            admins.insert(initialUser, new BCryptPasswordEncoder().encode(initialPassword));
            LOG.info("已创建初始管理员 {}", initialUser);
        } catch (DuplicateKeyException e) {
            // 多实例同时首次启动时，另一个实例已抢先创建，直接继续启动
            LOG.info("初始管理员 {} 已由其他实例创建，跳过", initialUser);
        }
    }

    /**
     * 初始密码不合格时启动失败，规则与修改密码共用（见 {@link AdminPasswordPolicy}）。
     *
     * @param password 初始密码
     */
    static void checkPassword(String password) {
        String violation = AdminPasswordPolicy.violation(password);
        if (violation != null) {
            throw new IllegalStateException("HUB_ADMIN_PASSWORD " + violation + "，请改成自己的强密码后再启动");
        }
    }
}
