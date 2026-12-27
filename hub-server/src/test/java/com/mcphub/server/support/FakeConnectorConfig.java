package com.mcphub.server.support;

import com.mcphub.core.Connector;
import com.mcphub.core.ConnectorHandle;
import com.mcphub.core.DatasourceDef;
import com.mcphub.core.FieldSpec;
import com.mcphub.core.FieldType;
import com.mcphub.core.GuardPolicy;
import java.util.List;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;

/**
 * 测试专用的假连接器：字段名与 MySQL、Redis 都不同，用来验证平台只按 FieldSpec 的标记处理字段。
 */
@TestConfiguration(proxyBeanMethods = false)
public class FakeConnectorConfig {

    /** 假连接器的类型。 */
    public static final String TYPE = "fake-ep";

    /** 假连接器的提示文字。 */
    public static final String NOTICE = "假连接器的提示";

    @Bean
    Connector fakeEndpointConnector() {
        return new FakeEndpointConnector();
    }

    /** url 是连接地址，region、zones 公开给工具使用者，note 两者都不是。 */
    static final class FakeEndpointConnector implements Connector {

        @Override
        public String type() {
            return TYPE;
        }

        @Override
        public String displayName() {
            return "假连接器";
        }

        @Override
        public String toolGroup() {
            return "fake";
        }

        @Override
        public List<FieldSpec> configFields() {
            return List.of(
                    new FieldSpec("url", "地址", FieldType.STRING, true, false, null, null, null, true, false),
                    new FieldSpec("region", "区域", FieldType.STRING, false, false, null, null, null, false, true),
                    new FieldSpec("zones", "可用区", FieldType.LIST, false, false, null, null, null, false, true),
                    new FieldSpec("note", "说明", FieldType.STRING, false, false, null, null, null, false, false),
                    new FieldSpec("password", "密码", FieldType.STRING, false, true, null, null, null, false, false));
        }

        @Override
        public String notice() {
            return NOTICE;
        }

        @Override
        public ConnectorHandle open(DatasourceDef def, GuardPolicy policy) {
            return new ConnectorHandle() {
                @Override
                public void ping() {
                }

                @Override
                public void close() {
                }
            };
        }
    }
}
