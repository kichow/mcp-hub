package com.mcphub.nacos;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;

class SecretRedactorTest {

    private static final String M = "******";

    private final SecretRedactor redactor = new SecretRedactor(List.of());

    private void assertRedacted(String type, String in, String out, int count) {
        Redacted r = redactor.redact(in, type);
        assertEquals(out, r.content(), "type=" + type);
        assertEquals(count, r.count(), "count, type=" + type);
    }

    @Test
    void properties() {
        assertRedacted("properties", "db.password=abc\nurl=x", "db.password=" + M + "\nurl=x", 1);
        assertRedacted("properties", "pwd = abc", "pwd = " + M, 1);
        assertRedacted("properties", "api-key: k", "api-key: " + M, 1);
        assertRedacted("properties", "token abc", "token " + M, 1);
        assertRedacted("properties", "\t  secret\t=\t s1  ", "\t  secret\t=\t " + M, 1);
    }

    @Test
    void yamlNestedAndListItems() {
        assertRedacted("yaml", "spring:\n  datasource:\n    password: abc\n    url: x\n",
                "spring:\n  datasource:\n    password: " + M + "\n    url: x\n", 1);
        assertRedacted("yaml", "users:\n- secret: s\n  name: n\n", "users:\n- secret: " + M + "\n  name: n\n", 1);
        assertRedacted("yaml", "token: |\n  line1\n  line2\nnext: 1", "token: " + M + "\nnext: 1", 1);
    }

    @Test
    void jsonRecursive() {
        assertRedacted("json", "{\"a\":{\"password\":\"x\"},\"list\":[{\"secret\":\"y\"}],\"n\":1}",
                "{\"a\":{\"password\":\"" + M + "\"},\"list\":[{\"secret\":\"" + M + "\"}],\"n\":1}", 2);
        // 非法 JSON（尾逗号）按文本规则处理
        assertRedacted("json", "{\n  \"password\": \"x\",\n  \"n\": 1,\n}",
                "{\n  \"password\": \"" + M + "\",\n  \"n\": 1,\n}", 1);
    }

    @Test
    void urlCredentials() {
        for (String type : new String[] {"properties", "yaml", "text", "xml", null}) {
            assertRedacted(type, "url: jdbc:mysql://root:p%40ss@10.0.0.1:3306/a",
                    "url: jdbc:mysql://root:" + M + "@10.0.0.1:3306/a", 1);
            assertRedacted(type, "cache: redis://:pw@h:6379", "cache: redis://:" + M + "@h:6379", 1);
        }
        assertRedacted("json", "{\"url\":\"redis://u:pw@h:6379/0\"}", "{\"url\":\"redis://u:" + M + "@h:6379/0\"}", 1);
    }

    @Test
    void xmlAndText() {
        assertRedacted("xml", "<password>abc</password>", "<password>" + M + "</password>", 1);
        assertRedacted("text", "token=abc", "token=" + M, 1);
    }

    @Test
    void extraKeys() {
        SecretRedactor r = new SecretRedactor(List.of("dbpass"));
        assertEquals(new Redacted("dbpass=" + M, 1), r.redact("dbpass=x", "properties"));
        assertEquals(new Redacted("password=" + M, 1), r.redact("password=x", "properties"));
        assertEquals(new Redacted("dbpass=x", 0), redactor.redact("dbpass=x", "properties"));
    }

    @Test
    void keyMatchUsesLastSegment() {
        assertRedacted("properties", "password.policy.enabled=true", "password.policy.enabled=true", 0);
        assertRedacted("properties", "spring.redis.password=x", "spring.redis.password=" + M, 1);
    }

    @Test
    void nonSecretUntouchedAndCountZero() {
        assertRedacted("properties", "server.port=8080", "server.port=8080", 0);
    }

    // ---------- 绕过尝试 ----------

    private void assertGone(String type, String in, String secret, int count) {
        Redacted r = redactor.redact(in, type);
        assertFalse(r.content().contains(secret), "type=" + type + " 泄露: " + r.content());
        assertEquals(count, r.count(), "count, type=" + type + ": " + r.content());
    }

    @Test
    void keyCaseAndWordForms() {
        for (String key : new String[] {"PASSWORD", "Password", "db_password", "DB_PASSWORD", "dbPassword",
                "secretKey", "secret-key", "secret_key", "SECRET_KEY", "clientSecret", "x-api-key", "apiKey",
                "APIKey", "accessKeySecret", "aws_secret_access_key", "privateKey", "oldPwd", "authToken",
                "my password", "list[0].password", "password[1]", "map[db.password]", "p\\u0061ssword"}) {
            assertRedacted("properties", key.replace(" ", "\\ ") + "=s3cr3t",
                    key.replace(" ", "\\ ") + "=" + M, 1);
        }
        // 键名后缀不是独立单词、或最后一段不是密钥的都不算
        for (String key : new String[] {"accessKeyId", "passwordless", "tokenizer", "pwdx", "password1x",
                "token.expire", "password.policy.enabled", "secretId"}) {
            assertRedacted("properties", key + "=v", key + "=v", 0);
        }
    }

    @Test
    void propertiesOddSpacingContinuationAndComments() {
        assertRedacted("properties", "password\t\t=\tabc", "password\t\t=\t" + M, 1);
        assertRedacted("properties", "password:abc", "password:" + M, 1);
        assertRedacted("properties", "password=abc\\\n    def\\\n    ghi\nnext=1",
                "password=" + M + "\nnext=1", 1);
        assertRedacted("properties", "password=\\\n  abc\nnext=1", "password=" + M + "\nnext=1", 1);
        // 键名或分隔符被续行拆开
        assertRedacted("properties", "spring.datasource.pass\\\n  word=x\nnext=1", "spring.datasource.password=" + M + "\nnext=1", 1);
        assertRedacted("properties", "password\\\n  =x\nnext=1", "password=" + M + "\nnext=1", 1);
        // 续行的非密钥值逐行原样保留
        assertRedacted("properties", "a=1,\\\n  2\nb=3", "a=1,\\\n  2\nb=3", 0);
        // 注释原样，但注释掉的旧密码同样替换
        assertRedacted("properties", "# 数据库配置\n! note\n#spring.datasource.password=old\n",
                "# 数据库配置\n! note\n#spring.datasource.password=" + M + "\n", 1);
        // 空值不替换
        assertRedacted("properties", "password=\npassword = ", "password=\npassword = ", 0);
        // 非密钥值里嵌的参数
        assertRedacted("properties", "url=jdbc:mysql://h/db?user=root&password=p@ss&useSSL=false",
                "url=jdbc:mysql://h/db?user=root&password=" + M + "&useSSL=false", 1);
        // 行内未加引号的值不以空白结束（密码可含空格），但遇到下一个键值时结束
        assertRedacted("properties", "JAVA_OPTS=-Xmx1g -Dpassword=abc -Dfoo=1",
                "JAVA_OPTS=-Xmx1g -Dpassword=" + M + " -Dfoo=1", 1);
        assertRedacted("properties", "JAVA_OPTS=-Xmx1g -Dspring.redis.password=def",
                "JAVA_OPTS=-Xmx1g -Dspring.redis.password=" + M, 1);
    }

    @Test
    void lineEndingsAndBomPreserved() {
        assertRedacted("properties", "\uFEFFa=1\r\npassword=abc\r\nb=2\r\n", "\uFEFFa=1\r\npassword=" + M + "\r\nb=2\r\n", 1);
        assertRedacted("yaml", "a: 1\r\ntoken: |\r\n  x\r\n  y\r\nb: 2\r\n", "a: 1\r\ntoken: " + M + "\r\nb: 2\r\n", 1);
        assertRedacted("text", "a=1\rtoken=abc\rb=2", "a=1\rtoken=" + M + "\rb=2", 1);
        assertRedacted("json", "\uFEFF{\"password\":\"x\"}", "\uFEFF{\"password\":\"" + M + "\"}", 1);
        // YAML 1.1 把 LS 当换行
        assertGone("yaml", "a: 1\u2028password: |\u2028  abc\u2028b: 2", "abc", 1);
    }

    @Test
    void yamlOddForms() {
        // 引号值只替换引号里面，保留引号
        assertRedacted("yaml", "password: \"a b c\"\npwd: 'x'\n", "password: \"" + M + "\"\npwd: '" + M + "'\n", 2);
        assertRedacted("yaml", "\"password\": abc\n'token' : def\n", "\"password\": " + M + "\n'token' : " + M + "\n", 2);
        assertRedacted("yaml", "db: {password: my pass, user: u}\n", "db: {password: " + M + ", user: u}\n", 1);
        assertRedacted("yaml", "- {secret: s, name: n}\n", "- {secret: " + M + ", name: n}\n", 1);
        assertRedacted("yaml", "- - token: t\n", "- - token: " + M + "\n", 1);
        // 块标量各种指示符，后续键保留，块后空行保留
        for (String indicator : new String[] {"|", ">", "|-", ">+", "|2", "|-2 # 注释"}) {
            assertRedacted("yaml", "a:\n  token: " + indicator + "\n    l1\n\n    l2\n\n  next: 1\n",
                    "a:\n  token: " + M + "\n\n  next: 1\n", 1);
        }
        assertRedacted("yaml", "- token: >\n    abc\n  name: n\n", "- token: " + M + "\n  name: n\n", 1);
        // 多行普通标量和多行引号
        assertRedacted("yaml", "password: abc\n  def\nb: 1\n", "password: " + M + "\nb: 1\n", 1);
        assertRedacted("yaml", "password: \"abc\n  def\"\nb: 1\n", "password: \"" + M + "\"\nb: 1\n", 1);
        // 密钥下的列表（含同缩进写法）和子映射整体替换
        assertRedacted("yaml", "secret:\n  - a\n  - b\nnext: 1\n", "secret: " + M + "\nnext: 1\n", 1);
        assertRedacted("yaml", "secret:\n- a\n- b\nnext: 1\n", "secret: " + M + "\nnext: 1\n", 1);
        assertRedacted("yaml", "token:\n  value: v\nnext: 1\n", "token: " + M + "\nnext: 1\n", 1);
        // null 值、注释、多文档
        assertRedacted("yaml", "password:\nnext: 1\n", "password:\nnext: 1\n", 0);
        assertRedacted("yaml", "# token: old\n---\npassword: a\n---\npassword: b\n...\n",
                "# token: " + M + "\n---\npassword: " + M + "\n---\npassword: " + M + "\n...\n", 3);
        // 密钥值带锚点时保留锚点；锚点在非密钥键上、被密钥键引用时锚点处同样替换
        assertRedacted("yaml", "password: &p abc\nother: *p\n", "password: &p " + M + "\nother: *p\n", 1);
        assertRedacted("yaml", "password: &p\n  abc\n", "password: &p " + M + "\n", 1);
        assertRedacted("yaml", "common: &pw abc\ndb:\n  password: *pw\n",
                "common: &pw " + M + "\ndb:\n  password: " + M + "\n", 2);
        // 非密钥块标量里的 properties 内容
        assertRedacted("yaml", "conf: |\n  db.password=abc\n  a=1\n", "conf: |\n  db.password=" + M + "\n  a=1\n", 1);
        // 双引号键名转义、显式键、冒号前空格
        assertRedacted("yaml", "\"p\\u0061ssword\": x\n", "\"p\\u0061ssword\": " + M + "\n", 1);
        assertRedacted("yaml", "? password\n: abc\nb: 1\n", "? password\n: " + M + "\nb: 1\n", 1);
        assertRedacted("yaml", "password  : abc\n", "password  : " + M + "\n", 1);
        // 非密钥键值里的占位符默认值
        assertRedacted("yaml", "url: jdbc:x://h/db?u=${DB_USER:root}&p=${DB_PASSWORD:abc}\n",
                "url: jdbc:x://h/db?u=${DB_USER:root}&p=${DB_PASSWORD:" + M + "}\n", 1);
        // 制表符分隔
        assertRedacted("yaml", "password:\tabc\n", "password:\t" + M + "\n", 1);
    }

    @Test
    void yamlNonSecretByteIdentical() {
        String yaml = "server:\n  port: 8080   # 端口\n  tokenCount: 3\nlist:\n  - a\n  - {x: 1}\nmsg: \"hi: there\"\n";
        assertRedacted("yaml", yaml, yaml, 0);
        String props = "a = 1\nb:2\n  c   3\n# 注释\n\nd=\\\n  e\n";
        assertRedacted("properties", props, props, 0);
    }

    @Test
    void jsonOddForms() {
        // 任意类型的值都替换，计数按键
        assertRedacted("json", "{\"token\":{\"a\":1},\"secret\":[1,2],\"pwd\":123,\"apiKey\":true,\"password\":null,\"x\":\"\"}",
                "{\"token\":\"" + M + "\",\"secret\":\"" + M + "\",\"pwd\":\"" + M + "\",\"apiKey\":\"" + M
                        + "\",\"password\":null,\"x\":\"\"}", 4);
        // 转义的键名
        assertRedacted("json", "{\"p\\u0061ssword\":\"x\"}", "{\"p\\u0061ssword\":\"" + M + "\"}", 1);
        // 深层嵌套数组
        assertRedacted("json", "[[[[{\"a\":[{\"secret\":\"y\"}]}]]]]", "[[[[{\"a\":[{\"secret\":\"" + M + "\"}]}]]]]", 1);
        // 重复键不泄露任何一个
        Redacted dup = redactor.redact("{\"password\":\"first\",\"password\":\"second\"}", "json");
        assertFalse(dup.content().contains("first") || dup.content().contains("second"), dup.content());
        // 字符串值里的 URL、内嵌配置
        assertRedacted("json", "{\"url\":\"jdbc:mysql://h/db?password=abc\",\"conf\":\"a=1\\ntoken=t\"}",
                "{\"url\":\"jdbc:mysql://h/db?password=" + M + "\",\"conf\":\"a=1\\ntoken=" + M + "\"}", 2);
        // 没有密钥时原样返回（保留原格式）
        String pretty = "{\n  \"a\" : 1.50,\n  \"b\" : [ 1, 2 ]\n}";
        assertRedacted("json", pretty, pretty, 0);
        // 改写时小数精度不变
        assertRedacted("json", "{\"a\":1.50,\"big\":123456789012345678901234567890,\"pwd\":\"x\"}",
                "{\"a\":1.50,\"big\":123456789012345678901234567890,\"pwd\":\"" + M + "\"}", 1);
        // 非法 JSON 的各种写法按文本规则
        assertGone("json", "{\"password\":\"x1\", 'secret': 'x2', token: x3} trailing", "x", 3);
        assertGone("json", "// c\n{\"pwd\": 12345}", "12345", 1);
        // 嵌套超过 Jackson 深度上限时按文本规则
        String deep = "[".repeat(3000) + "{\"secret\":\"deepvalue\"}" + "]".repeat(3000);
        assertGone("json", deep, "deepvalue", 1);
    }

    @Test
    void xmlOddForms() {
        assertRedacted("xml", "<config>\n  <db.password>\n    abc\n  </db.password >\n</config>",
                "<config>\n  <db.password>" + M + "</db.password >\n</config>", 1);
        assertRedacted("xml", "<Password><![CDATA[a<b]]></Password>", "<Password>" + M + "</Password>", 1);
        assertRedacted("xml", "<ds password=\"abc\" user='u' token='t'/>", "<ds password=\"" + M + "\" user='u' token='" + M + "'/>", 2);
        assertRedacted("xml", "<property name=\"password\" value=\"abc\"/>", "<property name=\"password\" value=\"" + M + "\"/>", 1);
        assertRedacted("xml", "<entry key=\"apiKey\">k</entry>", "<entry key=\"apiKey\">" + M + "</entry>", 1);
        assertRedacted("xml", "<ns:secret>s</ns:secret>", "<ns:secret>" + M + "</ns:secret>", 1);
        assertRedacted("xml", "<!-- <password>old</password> -->", "<!-- <password>" + M + "</password> -->", 1);
        assertRedacted("html", "<script>var token = \"abc\";</script>", "<script>var token = \"" + M + "\";</script>", 1);
        assertRedacted("xml", "<url>jdbc:x://h/db?a=1&amp;password=abc</url>", "<url>jdbc:x://h/db?a=1&amp;password=" + M + "</url>", 1);
        assertRedacted("html", "<input name=password value=abc>", "<input name=password value=" + M + ">", 1);
        assertRedacted("xml", "<password/><token></token><a>1</a>", "<password/><token></token><a>1</a>", 0);
    }

    @Test
    void textOddForms() {
        assertRedacted("text", "export DB_PASSWORD=\"abc\"", "export DB_PASSWORD=\"" + M + "\"", 1);
        assertRedacted("text", "  - password: a b c", "  - password: " + M, 1);
        assertRedacted("text", "user=a password=b c=d", "user=a password=" + M + " c=d", 1);
        assertRedacted("text", "Token:abc", "Token:" + M, 1);
        // 行首键名的值取到行尾；行内的值遇到分隔符结束
        assertRedacted(null, "secret=a; token=b", "secret=" + M, 1);
        assertRedacted(null, "x secret=a; token=b", "x secret=" + M + "; token=" + M, 2);
        assertRedacted("TEXT", "http://h:8080/x time: 10:30", "http://h:8080/x time: 10:30", 0);
        assertRedacted("toml", "password = 'abc'", "password = '" + M + "'", 1);
        assertRedacted("text", "数据库 password：abc", "数据库 password：" + M, 1);
    }

    @Test
    void urlOddForms() {
        assertRedacted("text", "redis://:p@ss@h:6379/0", "redis://:" + M + "@h:6379/0", 1);
        assertRedacted("text", "mongodb://u:p%3Aw@h1,h2/db?x=1", "mongodb://u:" + M + "@h1,h2/db?x=1", 1);
        assertRedacted("text", "a=\"http://u:p@h\",b=\"x@y\"", "a=\"http://u:" + M + "@h\",b=\"x@y\"", 1);
        assertRedacted("text", "jdbc:oracle:thin:scott/tiger@//h:1521/s", "jdbc:oracle:thin:scott/" + M + "@//h:1521/s", 1);
        assertRedacted("text", "http://user@h/ ftp://u:@h", "http://user@h/ ftp://u:@h", 0);
    }

    @Test
    void idempotentAndVeryLongLines() {
        String in = "password=abc\nurl=redis://:pw@h\n<token>t</token>";
        Redacted once = redactor.redact(in, "text");
        assertEquals(3, once.count());
        assertEquals(new Redacted(once.content(), 0), redactor.redact(once.content(), "text"));
        String longValue = "x".repeat(1_000_000);
        for (String type : new String[] {"properties", "yaml", "text", "json"}) {
            assertGone(type, "password: " + longValue, longValue, 1);
            String plain = "a".repeat(1_000_000) + " b=" + "\"".repeat(1000);
            assertEquals(0, redactor.redact(plain, type).count());
        }
        assertGone("yaml", "password: \"" + "\\\"".repeat(200_000) + "\"", "\\\"\\\"", 1);
        // 长前缀加大量键值对不应退化成平方级
        String many = "-".repeat(200_000) + " a=1".repeat(200_000) + " token=t";
        assertGone("text", many, "token=t", 1);
    }

    @Test
    void nullEmptyAndBadExtraPatterns() {
        assertEquals(new Redacted(null, 0), redactor.redact(null, "yaml"));
        assertEquals(new Redacted("", 0), redactor.redact("", "json"));
        assertEquals(new Redacted("a=1", 0), new SecretRedactor(null).redact("a=1", null));
        var e = assertThrows(IllegalArgumentException.class, () -> new SecretRedactor(List.of("ok", "bad[")));
        assertTrue(e.getMessage().contains("bad["), e.getMessage());
        // 额外规则忽略空项、整段匹配且忽略大小写
        SecretRedactor r = new SecretRedactor(List.of(" ", "db_?pass"));
        assertEquals(new Redacted("DB_PASS=" + M + "\nmydbpass=x", 1), r.redact("DB_PASS=y\nmydbpass=x", "properties"));
    }

    // ---------- 修复轮 1（R26） ----------

    @Test
    void textAndUnknownTypesRunYamlRules() {
        for (String type : new String[] {"text", null, "html", "unknown"}) {
            assertRedacted(type, "jwt:\n  private-key: |\n    -----BEGIN KEY-----\n    MIIEabc\n    -----END KEY-----\nother: 1\n",
                    "jwt:\n  private-key: " + M + "\nother: 1\n", 1);
            assertRedacted(type, "spring:\n  datasource:\n    password:\n      s3cr3t\n",
                    "spring:\n  datasource:\n    password: " + M + "\n", 1);
            assertRedacted(type, "token:\n  - abc\n  - def\n", "token: " + M + "\n", 1);
        }
    }

    @Test
    void inlineValueStopsBeforeNextKey() {
        assertRedacted("text", "a=1 password=x token='y'", "a=1 password=" + M + " token='" + M + "'", 2);
        assertRedacted("text", "a=1 password=x token=\"y\" secret=z", "a=1 password=" + M + " token=\"" + M + "\" secret=" + M, 3);
        assertRedacted("properties", "jvm=-Dpassword=x -Dtoken=\"y\"", "jvm=-Dpassword=" + M + " -Dtoken=\"" + M + "\"", 2);
        assertRedacted("yaml", "args: -Dpassword=x -Dtoken=\"y\"", "args: -Dpassword=" + M + " -Dtoken=\"" + M + "\"", 2);
        // 值里含空格但后面不是键值，照样整段替换
        assertRedacted("text", "a=1 password=my secret phrase", "a=1 password=" + M, 1);
    }

    @Test
    void yamlMultiLineQuotedScalars() {
        assertRedacted("yaml", "a:\n  password: \"abc\n  def\"\n  b: 1\n", "a:\n  password: \"" + M + "\"\n  b: 1\n", 1);
        assertRedacted("yaml", "password: \"abc\ndef\"\nnext: 1\n", "password: \"" + M + "\"\nnext: 1\n", 1);
        assertRedacted("yaml", "password: 'abc\ndef'\nnext: 1\n", "password: '" + M + "'\nnext: 1\n", 1);
        assertRedacted("yaml", "- password: \"abc\n  def\"\n", "- password: \"" + M + "\"\n", 1);
        assertRedacted("yaml", "password: 'it''s\n  x'\nb: 1\n", "password: '" + M + "'\nb: 1\n", 1);
        // 一直没有收尾引号：替换到结尾
        assertGone("yaml", "password: \"abc\ndef\nghi: 1\n", "ghi", 1);
        // 同一行的流式写法：引号内替换后接着查后面的键
        assertRedacted("text", "{\"password\": \"x\", \"token\": \"y\", \"a\": 1}",
                "{\"password\": \"" + M + "\", \"token\": \"" + M + "\", \"a\": 1}", 2);
    }

    @Test
    void jsonDuplicateKeysAndKeyUrls() {
        for (String second : new String[] {"\"\"", "null", "\"" + M + "\"", "\"y\""}) {
            Redacted r = redactor.redact("{\"password\":\"LEAK\",\"password\":" + second + "}", "json");
            assertFalse(r.content().contains("LEAK"), r.content());
            assertTrue(r.count() >= 1, r.content());
        }
        assertRedacted("json", "{\"jdbc:mysql://root:pw@h/db\": 1}", "{\"jdbc:mysql://root:" + M + "@h/db\": 1}", 1);
        assertRedacted("json", "{\"b\":2,\"redis://:pw@h\":{\"x\":1},\"c\":3}", "{\"b\":2,\"redis://:" + M + "@h\":{\"x\":1},\"c\":3}", 1);
        // 非法 JSON 里密钥的值是对象：对象各行都替换
        assertGone("json", "{\"password\": {\n  \"value\": \"x\"\n},}", "\"x\"", 1);
        for (int depth : new int[] {400, 999, 1001, 5000}) {
            assertGone("json", "[".repeat(depth) + "{\"password\":\"LEAK\"}" + "]".repeat(depth), "LEAK", 1);
        }
    }

    @Test
    void xmlRound1() {
        assertRedacted("xml", "<property name=\"password\" value=\"a>b\"/>", "<property name=\"password\" value=\"" + M + "\"/>", 1);
        assertRedacted("yaml", "x: <property name=\"password\" value=\"a>b\"/>", "x: <property name=\"password\" value=\"" + M + "\"/>", 1);
        assertRedacted("xml", "<property>\n  <name>db.password</name>\n  <value>hunter2</value>\n</property>\n<property><name>a</name><value>1</value></property>",
                "<property>\n  <name>db.password</name>\n  <value>" + M + "</value>\n</property>\n<property><name>a</name><value>1</value></property>", 1);
        assertRedacted("html", "<input name=password value=a/b>", "<input name=password value=" + M + ">", 1);
        assertRedacted("html", "<input name=password value=abc/>", "<input name=password value=" + M + "/>", 1);
        assertRedacted("xml", "<password>unclosed\nnext", "<password>" + M + "\nnext", 1);
        assertRedacted("xml", "<a>1</a><password>x</password><password>y</password>",
                "<a>1</a><password>" + M + "</password><password>" + M + "</password>", 2);
    }

    @Test
    void urlRound1() {
        assertRedacted("text", "url=ftp://me@x.com:pw@host/", "url=ftp://me@x.com:" + M + "@host/", 1);
        assertRedacted("text", "url=redis://:p#ss@h:6379", "url=redis://:" + M + "@h:6379", 1);
        assertRedacted("text", "u=redis://u:pa/ss@h", "u=redis://u:" + M + "@h", 1);
        assertRedacted("text", "url=mongodb+srv://u:p@ss:w@cluster0/x", "url=mongodb+srv://u:" + M + "@cluster0/x", 1);
        assertRedacted("text", "u=http://user:pass@[fe80::1]:80/", "u=http://user:" + M + "@[fe80::1]:80/", 1);
        // 端口加路径不是密码
        assertRedacted("text", "http://h:8080?u=a@b.com http://h:80/api?e=a@b.com", "http://h:8080?u=a@b.com http://h:80/api?e=a@b.com", 0);
        // 不带 scheme 的 user:pass@host，只认整个值或列表项
        assertRedacted("properties", "addresses=user:pass@host:5672", "addresses=user:" + M + "@host:5672", 1);
        assertRedacted("properties", "addresses=u:p1@h1:5672,u:p2@h2:5672", "addresses=u:" + M + "@h1:5672,u:" + M + "@h2:5672", 2);
        assertRedacted("yaml", "addresses: user:pass@host\nlist:\n  - u:p@[::1]:1\n", "addresses: user:" + M + "@host\nlist:\n  - u:" + M + "@[::1]:1\n", 2);
        assertRedacted("text", "mail me at bob:hi@example.com today", "mail me at bob:hi@example.com today", 0);
    }

    @Test
    void textRound1() {
        assertRedacted("text", "{password:'x'}", "{password:'" + M + "'}", 1);
        assertRedacted("text", "foo password:\"x\"", "foo password:\"" + M + "\"", 1);
        assertRedacted("text", "password='it''s'", "password='" + M + "'", 1);
        assertRedacted("properties", "credentials=x\nsecrets=y\npasswords=z\ntokens=w\npassword1=v\ndb_password_2=u\naccessKeyId=k",
                "credentials=" + M + "\nsecrets=" + M + "\npasswords=" + M + "\ntokens=" + M + "\npassword1=" + M
                        + "\ndb_password_2=" + M + "\naccessKeyId=k", 6);
    }

    @Test
    void failsClosed() {
        for (Supplier<Throwable> failure : List.<Supplier<Throwable>>of(
                () -> new IllegalStateException("boom"), StackOverflowError::new)) {
            SecretRedactor broken = new SecretRedactor(List.of(), () -> {
                Throwable t = failure.get();
                if (t instanceof RuntimeException e) {
                    throw e;
                }
                throw (Error) t;
            });
            Redacted r = broken.redact("password=abc\nother=1", "properties");
            assertEquals(M, r.content());
            assertTrue(r.count() >= 1);
        }
    }

    @Test
    void longCandidatesForExtraPatternsAreSecret() {
        SecretRedactor r = new SecretRedactor(List.of("(a|aa)+b"));
        String key = "a".repeat(300);
        assertEquals(new Redacted(key + "=" + M, 1), r.redact(key + "=v", "properties"));
        assertEquals(new Redacted(key + "=v", 0), redactor.redact(key + "=v", "properties"));
    }

    @Test
    void adversarialInputsStayLinear() {
        int n = 1_000_000;
        String[][] cases = {
            {"text", ":thin:a/".repeat(n / 8)},
            {"text", "<password>".repeat(n / 10)},
            {"yaml", "<password>".repeat(n / 10)},
            {"text", "<" + "a".repeat(n)},
            {"xml", "<" + "a".repeat(n)},
            {"properties", "<" + "a".repeat(n)},
            {"json", "<" + "a".repeat(n)},
            {"xml", "<x " + "a".repeat(n) + ">"},
            {"xml", "<x " + "a ".repeat(n / 2) + ">"},
            {"xml", "<x " + "password='a' ".repeat(n / 13) + ">"},
            {"xml", "<a \"".repeat(n / 4)},
            {"text", "password=".repeat(n / 9)},
            {"text", "a=1, ".repeat(n / 5)},
            {"text", "a=1 password=x".repeat(n / 14)},
            {"text", "\"" + "a".repeat(n)},
            {"text", "\"a: ".repeat(n / 4)},
            {"text", "://a:" + "a:".repeat(n / 2)},
            {"text", "x://u:p@".repeat(n / 8)},
            {"text", "://" + "a@".repeat(n / 2)},
            {"text", "=a:b".repeat(n / 4)},
            {"text", ",a:b@".repeat(n / 5)},
            {"json", "[".repeat(n)},
            {"json", "{\"password\":".repeat(n / 12)},
            {"yaml", "password:\n".repeat(n / 10)},
            {"yaml", "password: \"\n".repeat(n / 12)},
            {"yaml", "password: *" + "a".repeat(n) + " b"},
            {"properties", "\\".repeat(n)},
            {"properties", "password=a\\\n".repeat(n / 12)},
            {"text", "[".repeat(n) + "=x"},
            {"text", "a" + "]".repeat(n) + "=x"},
            {"properties", "a[".repeat(n / 2) + "=x"},
            {"text", "-".repeat(n / 2) + " a=1".repeat(n / 8)},
        };
        for (String[] c : cases) {
            long start = System.nanoTime();
            redactor.redact(c[1], c[0]);
            long ms = (System.nanoTime() - start) / 1_000_000;
            assertTrue(ms < 2000, c[0] + " " + c[1].substring(0, 12) + "... took " + ms + " ms");
        }
    }

    // ---------- 修复轮 2（R27） ----------

    @Test
    void textKeyValueLinesWithColonLaterAreScanned() {
        assertRedacted("text", "jdbc.password=Pa: ss", "jdbc.password=" + M, 1);
        assertRedacted("text", "user=bob password=hunter2 msg: login failed", "user=bob password=" + M + " msg: login failed", 1);
        assertGone("text", "PASSWORD=abc TOKEN=def LOG: x", "abc", 1);
        assertGone("text", "PASSWORD=abc TOKEN=def LOG: x", "def", 1);
        assertRedacted("text", "a=1 password=abc  token: t", "a=1 password=" + M + "  token: " + M, 2);
        // yaml 键名带空格时按整行规则，值照样替换
        assertRedacted("yaml", "my password: abc\n", "my password: " + M + "\n", 1);
    }

    @Test
    void bracketValuesMaskedToMatchingBracket() {
        assertRedacted("yaml", "auth: {tokens: [t1, t2], user: u}\n", "auth: {tokens: " + M + ", user: u}\n", 1);
        assertRedacted("yaml", "auth: {token: {v: x, w: y}}\n", "auth: {token: " + M + "}\n", 1);
        assertRedacted("text", "a=1 token={\"v\":\"x\"} b=2", "a=1 token=" + M + " b=2", 1);
        assertRedacted("text", "a=1 token=[\"x]\", 'y'] b=2", "a=1 token=" + M + " b=2", 1);
        assertRedacted("json", "{\"tokens\":[\"t1\",\"t2\"],}", "{\"tokens\":" + M + ",}", 1);
        // 没有配对的括号：替换到行尾
        assertRedacted("text", "a=1 token=[x, y\nnext=1", "a=1 token=" + M + "\nnext=1", 1);
    }

    @Test
    void jsonDuplicatesRewrittenByTokens() {
        assertRedacted("json", "{\"a\":1,\"a\":2,\"password\":{\"v\":\"x\"}}", "{\"a\":1,\"a\":2,\"password\":\"" + M + "\"}", 1);
        assertRedacted("json", "{\"a\":1,\"a\":2,\"apiKeys\":[\"k1\",\"k2\"]}", "{\"a\":1,\"a\":2,\"apiKeys\":\"" + M + "\"}", 1);
        assertRedacted("json", "{\"password\":\"x\",\"password\":\"\"}", "{\"password\":\"" + M + "\",\"password\":\"\"}", 1);
        assertRedacted("json", "{\"password\":\"x\",\"password\":null}", "{\"password\":\"" + M + "\",\"password\":null}", 1);
        assertRedacted("json", "{\"password\":\"x\",\"password\":\"" + M + "\"}", "{\"password\":\"" + M + "\",\"password\":\"" + M + "\"}", 1);
        // 原格式保留，只替换值所在的那一段
        assertRedacted("json", "{\n  \"a\" : 1.50,\n  \"token\" : [ 1,\n 2 ],\n  \"b\" : \"x\"\n}",
                "{\n  \"a\" : 1.50,\n  \"token\" : \"" + M + "\",\n  \"b\" : \"x\"\n}", 1);
        // 多个根值、尾部多余内容按文本规则
        assertGone("json", "{\"a\":1} {\"password\":\"LEAK\"}", "LEAK", 1);
    }

    @Test
    void hadoopCdataName() {
        assertRedacted("xml", "<property><name><![CDATA[db.password]]></name><value>x</value></property>",
                "<property><name><![CDATA[db.password]]></name><value>" + M + "</value></property>", 1);
    }

    @Test
    void urlRound2() {
        assertRedacted("text", "redis://u:123/abc@h:6379", "redis://u:" + M + "@h:6379", 1);
        assertRedacted("text", "redis://:p'ss@h", "redis://:" + M + "@h", 1);
        assertRedacted("text", "redis://:p\"ss@h", "redis://:" + M + "@h", 1);
        // 不带 scheme 的规则不把时间当成凭据
        assertRedacted("text", "at=10:00:01@thread-1", "at=10:00:01@thread-1", 0);
    }

    @Test
    void hadoopNameShapesStayLinear() {
        int n = 1_000_000;
        for (String in : new String[] {"<name>".repeat(n / 6) + "</name>", "<key>x ".repeat(n / 7) + "</key>"}) {
            long start = System.nanoTime();
            redactor.redact(in, "xml");
            long ms = (System.nanoTime() - start) / 1_000_000;
            assertTrue(ms < 2000, in.substring(0, 12) + "... took " + ms + " ms");
        }
    }

    // ---------- 修复轮 3（R28） ----------

    @Test
    void oddYamlKeysStillMaskBlocks() {
        for (String type : new String[] {"yaml", "text", null}) {
            assertRedacted(type, "my password: |\n  s3cr3t\nnext: 1", "my password: " + M + "\nnext: 1", 1);
            assertRedacted(type, "my password:\n  s3cr3t\nnext: 1", "my password: " + M + "\nnext: 1", 1);
            assertRedacted(type, "Admin Token:\n  - abc\n  - def", "Admin Token: " + M, 1);
            assertRedacted(type, "- db password: >\n    s3cr3t\n", "- db password: " + M + "\n", 1);
            assertRedacted(type, "a=b token: |\n  s3cr3t\n", "a=b token: " + M + "\n", 1);
            // N1 的写法保持
            assertRedacted(type, "jdbc.password=Pa: ss", "jdbc.password=" + M, 1);
            assertRedacted(type, "user=bob password=hunter2 msg: login failed", "user=bob password=" + M + " msg: login failed", 1);
            assertGone(type, "PASSWORD=abc TOKEN=def LOG: x", "abc", 1);
            assertRedacted(type, "a=1 password=abc  token: t", "a=1 password=" + M + "  token: " + M, 2);
        }
        String real = "msg: hello world: x\nsome key: value\n\"quoted key\": v\n"
                + "pattern: '%d{yyyy-MM-dd HH:mm:ss} [%thread] %-5level %logger{36} - msg: %msg%n'\n";
        assertRedacted("yaml", real, real, 0);
        assertRedacted("text", real, real, 0);
    }

    @Test
    void bracketValuesAcrossLines() {
        assertRedacted("yaml", "c: {token: [a,\n  b]}\nd: 1\n", "c: {token: " + M + "}\nd: 1\n", 1);
        assertRedacted("text", "a=1 token=[x,\ny] b=2", "a=1 token=" + M + " b=2", 1);
        assertRedacted("text", "token=[x,\n y, \"]\"\n] tail=1", "token=" + M + " tail=1", 1);
        assertRedacted("json", "{\n  \"a\": 1, \"tokens\": [\n    \"t1\"\n  ],\n}", "{\n  \"a\": 1, \"tokens\": " + M + ",\n}", 1);
        assertGone("json", "\"a\": 1, \"password\": {\n \"v\": \"x\"", "\"x\"", 1);
        // 密钥键的流式值跨行、后续行不缩进
        assertRedacted("yaml", "token: [a,\nb]\nnext: 1\n", "token: " + M + "\nnext: 1\n", 1);
        // 一直没有配对：替换到缩进块结束
        assertRedacted("yaml", "c: {token: [a,\n    b,\n    c\nd: 1\n", "c: {token: " + M + "\nd: 1\n", 1);
        // 括号后又开新括号
        assertRedacted("text", "a=1 token=[x,\ny] secret={p:\nq} z=1", "a=1 token=" + M + " secret=" + M + " z=1", 2);
    }

    @Test
    void crossLineBracketsStayLinear() {
        int n = 1_000_000;
        String[][] cases = {
            {"text", "a=1 token=[x\n".repeat(n / 13)},
            {"yaml", "a: {token: [x\n".repeat(n / 14)},
            {"text", "a=1 token=[\n" + "[\n".repeat(n / 2)},
            {"text", "a=1 token=[\n" + "  [\n".repeat(n / 8) + "  ]\n".repeat(n / 8) + "]"},
            {"json", "{\n\"tokens\": [\n" + "\"x\", [\n".repeat(n / 8)},
        };
        for (String[] c : cases) {
            long start = System.nanoTime();
            redactor.redact(c[1], c[0]);
            long ms = (System.nanoTime() - start) / 1_000_000;
            assertTrue(ms < 2000, c[0] + " " + c[1].substring(0, 12) + "... took " + ms + " ms");
        }
    }

    // ---------- 修复轮 4（R29） ----------

    @Test
    void lineStartBracketValueMasksWholeTail() {
        for (String type : new String[] {"text", null, "yaml"}) {
            assertRedacted(type, "db.password=[Kd]9x#", "db.password=" + M, 1);
            assertRedacted(type, "db.password=[Kd] 9x#\nnext=1", "db.password=" + M + "\nnext=1", 1);
            assertRedacted(type, "password=[x] y", "password=" + M, 1);
            assertRedacted(type, "token=[1,2]rest", "token=" + M, 1);
            assertRedacted(type, "password={a}b c", "password=" + M, 1);
            assertRedacted(type, "export TOKEN=[x]y", "export TOKEN=" + M, 1);
            // 括号后是空白加注释、或下一个键值时只替换括号
            assertRedacted(type, "token=[1,2] # note", "token=" + M + " # note", 1);
            assertRedacted(type, "token=[1,2] b=2", "token=" + M + " b=2", 1);
            // 跨行的行首括号值，配对之后还有内容也一起替换
            assertRedacted(type, "token=[1,\n2]rest\nnext=1", "token=" + M + "\nnext=1", 1);
        }
        assertRedacted("text", "a=1 token=[x,\ny] b=2", "a=1 token=" + M + " b=2", 1);
    }

    @Test
    void bracketBudgetExhaustionFailsClosed() {
        StringBuilder sb = new StringBuilder();
        for (int k = 0; k < 40; k++) {
            sb.append('p').append(k).append(".password=[abc\n").append("x=1\n".repeat(200));
        }
        sb.append("api.token=[t1,\nt2_LEAK]\nend=1\n");
        Redacted r = redactor.redact(sb.toString(), "text");
        assertFalse(r.content().contains("t2_LEAK"));
        assertTrue(r.count() >= 1);
    }

    @Test
    void tailAfterMultiLineBracketGetsFullLineRules() {
        assertRedacted("text", "a=1 token=[x,\ny] password: |\n  s3cr3t\nnext=1",
                "a=1 token=" + M + " password: " + M + "\nnext=1", 2);
        assertRedacted("text", "a=1 token=[x,\ny] password=\"q\nr\"\nnext=1",
                "a=1 token=" + M + " password=\"" + M + "\"\nnext=1", 2);
        assertRedacted("yaml", "a: {token: [x,\n  y], password: |\n  s3cr3t\n}\nnext: 1\n",
                "a: {token: " + M + ", password: " + M + "\n}\nnext: 1\n", 2);
        // 文本里的引号值跨行
        assertRedacted("text", "password=\"q\nr\" tail=1\nnext=1", "password=\"" + M + "\" tail=1\nnext=1", 1);
    }

    @Test
    void unmatchedSingleQuoteInsideBracketIsLiteral() {
        assertRedacted("yaml", "token: [it's, x]\nserver:\n  port: 8080\nlist: a]\nnext: 1\n",
                "token: " + M + "\nserver:\n  port: 8080\nlist: a]\nnext: 1\n", 1);
        assertRedacted("text", "token=[it's, x]\nserver.port=8080\nlist=a]\nnext=1",
                "token=" + M + "\nserver.port=8080\nlist=a]\nnext=1", 1);
        assertRedacted("text", "a=1 token=[it's,\nx] b=2", "a=1 token=" + M + " b=2", 1);
    }

    @Test
    void round4ShapesStayLinear() {
        int n = 1_000_000;
        String near = "x".repeat(64 * 1024 - 200);
        String[][] cases = {
            {"text", ("token=[a\n" + near + "\n").repeat(n / (64 * 1024))},
            {"text", "token=[a\n".repeat(n / 9)},
            {"text", ("token=[a\n" + "y=1\n".repeat(50)).repeat(n / 209)},
            {"text", "token=[\n" + "'\"\n".repeat(n / 3)},
            {"text", "token=[" + "'a' \"b\" ".repeat(n / 8)},
            {"yaml", "a: {token: [\n" + "  {b: [\n".repeat(n / 16) + "  ]}\n".repeat(n / 16)},
            {"text", "a=1 token=[x,\n" + "y] token=[z,\n".repeat(n / 14) + "w]"},
            {"text", "a=1 password=\"x\n" + "y\" password=\"z\n".repeat(n / 16) + "w\""},
            {"text", "token=[a\n" + "  x\n".repeat(n / 4)},
            {"text", ("a=b ".repeat(200) + "token: x\n").repeat(n / 809)},
        };
        for (String[] c : cases) {
            long start = System.nanoTime();
            redactor.redact(c[1], c[0]);
            long ms = (System.nanoTime() - start) / 1_000_000;
            assertTrue(ms < 2000, c[0] + " " + c[1].substring(0, 12) + "... took " + ms + " ms");
        }
    }

    // ---------- R30 ----------

    @Test
    void inlineBracketValueKeepsTrailingCharacters() {
        assertRedacted("text", "a=1 password=[x]y b=2", "a=1 password=" + M + " b=2", 1);
        assertGone("text", "a=1 token=[x,\ny]z b=2", "z", 1);
        assertRedacted("text", "a=1 token=[x,\ny]z b=2", "a=1 token=" + M + " b=2", 1);
        assertRedacted("yaml", "c: {token: [a]x, user: u}\n", "c: {token: " + M + ", user: u}\n", 1);
        // 括号后紧跟分隔符时照旧到括号为止
        assertRedacted("yaml", "auth: {tokens: [t1, t2], user: u}\n", "auth: {tokens: " + M + ", user: u}\n", 1);
    }
}
