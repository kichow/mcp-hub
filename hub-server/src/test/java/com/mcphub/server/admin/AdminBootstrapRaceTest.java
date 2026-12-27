package com.mcphub.server.admin;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.mcphub.server.store.AdminRepository;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;

class AdminBootstrapRaceTest {

    @Test
    void duplicateInsertFromOtherInstanceIsTolerated() {
        AtomicInteger inserts = new AtomicInteger();
        // 模拟检查后、插入前被另一个实例抢先创建
        AdminRepository racing = new AdminRepository(null) {
            @Override
            public long countWithPassword() {
                return 0;
            }

            @Override
            public long insert(String username, String passwordHash) {
                inserts.incrementAndGet();
                throw new DuplicateKeyException("uk_username");
            }
        };
        AdminBootstrap bootstrap = new AdminBootstrap(racing, "root", "Strong-pass-123");
        assertDoesNotThrow(() -> bootstrap.run(null));
        assertEquals(1, inserts.get());
    }
}
