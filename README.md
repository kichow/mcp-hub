# MCP Hub

**源码公开，仅限非商业用途。** 许可范围和再分发要求见[使用许可](#使用许可)。

MCP Hub 让客户端用一个个人令牌通过 `/mcp` 查询 MySQL、达梦、ClickHouse 和 Redis，查看 Nacos 配置与服务注册信息，用 LogQL 检索 Loki 日志和指标，查看 Kafka 和 RocketMQ 主题与消费积压并按需读取消息，用 PromQL 查询 Prometheus 指标、查看告警和采集目标，还可通过 Tempo 和 SkyWalking 定位慢调用、错误和上下游调用关系，用 XXL-JOB 查询定时任务、调度记录和失败阶段。管理员在管理后台（`/admin/`）或 `/admin/api` 配置数据源、令牌和数据权限，所有工具调用都会写入审计。MySQL 写入默认关闭，管理员可按人授予 `INSERT`、`UPDATE`、`DELETE` 权限，通过 `sql_execute` 单独执行。

各类数据源的字段、行为和已知局限见下面的「MySQL 数据源」、[ClickHouse 数据源](#clickhouse-数据源)、「达梦数据源」「Redis 数据源」「Nacos 数据源」、[Loki 数据源](#loki-数据源)、[Kafka 数据源](#kafka-数据源)、[Prometheus 数据源](#prometheus-数据源)、[RocketMQ 数据源](#rocketmq-数据源)、[Tempo 与 SkyWalking 数据源](#tempo-与-skywalking-数据源) 和 [XXL-JOB 数据源](#xxl-job-数据源)。从旧版本升级前请先看「从旧版本升级」。

## 快速开始（单实例）

前提：已安装 Docker（含 Compose）和 `openssl`。

```bash
cd deploy
cp .env.example .env
# 生成主密钥并填进 .env 的 HUB_MASTER_KEY（macOS/Linux 示例）
echo "主密钥：$(openssl rand -base64 32)"
vi .env        # 填 HUB_MASTER_KEY，并改掉 HUB_DB_PASSWORD、HUB_ADMIN_PASSWORD
docker compose up -d --build
docker compose ps          # hub 显示 healthy 即可
curl -s http://localhost:8080/actuator/health
```

首次构建会在镜像里下载 Maven 依赖，需要几分钟；网络不稳导致构建失败时，直接重新执行 `docker compose up -d --build`（依赖已做缓存，重试会接着下载）。启动时会自动执行表结构迁移，并用 `HUB_ADMIN_USER` / `HUB_ADMIN_PASSWORD` 创建初始管理员（库里已有带密码的账号后这两个变量不再生效）。

**初始管理员密码不合格时启动失败**：`.env.example` 里的示例值（`change-me` 开头，不区分大小写）、少于 12 个字符、超过 72 字节（按 UTF-8 计，一个汉字 3 字节；bcrypt 只能处理 72 字节）都会让首次启动失败，日志里会指明 `HUB_ADMIN_PASSWORD` 和原因。只在库里没有任何带密码的账号、确实要创建初始管理员时检查。

停止并清理：`docker compose down`（加 `-v` 同时删除平台数据库的数据卷）。

## 从旧版本升级

结论：**升级前先备份平台库；先停掉全部旧实例，再启动新版本，不能滚动升级；升级后不能直接回滚。**

```bash
cd deploy
# 1. 备份平台库（至少备份 hub_datasource 表；下面以自带的 MySQL 为例）
docker compose exec -T mysql sh -c 'mysqldump --no-tablespaces -u"$MYSQL_USER" -p"$MYSQL_PASSWORD" mcp_hub' > mcp_hub-backup.sql
# 2. 停掉全部旧实例（多实例部署要停掉每一个实例，平台库保持运行）
docker compose stop hub          # 多实例：docker compose -f docker-compose.multi.yml stop hub1 hub2
# 3. 启动新版本（多实例：docker compose -f docker-compose.multi.yml up -d --build，入口变为 8081）
docker compose up -d --build
```

- **密文格式在启动时迁移**：新版本第一个实例启动时，会把库里全部数据源密码的密文换成新格式（绑定数据源 id 的子密钥加密），不改版本号，不会触发重连。迁移后旧版本读不了新格式，回滚到旧版本时所有数据源都会显示「需要重填密码」，所以升级前请备份平台库；要回滚就连同备份一起恢复。
- **不能滚动升级**：新旧实例混跑时，旧实例读不了已迁移的密文，数据源全部报需要重填；管理员 Cookie 的格式也变了，新旧实例互不认可，后台登录态会来回失效。所以必须先停掉全部旧实例，再启动新版本。升级后已登录的管理员需要重新登录一次。
- **配置取值超出范围时启动失败**：新版本在启动时校验平台配置（以 `HubConfigValidation` 为准），旧配置里超出下面范围的值会让新版本启动失败，日志里写明是哪一项，改到范围内再启动：
  - `hub.retire-grace`、`hub.idle-timeout`：不能小于 620 秒。默认值改为 `630s` 和 `15m`；自定义过旧默认值 `330s`、`10m` 这类更小的值时要调大。
  - `hub.guard.sql-timeout-seconds`、`hub.guard.redis-timeout-seconds`：1 到 300。
  - `hub.guard.max-rows`：1 到 10000；`hub.guard.default-rows`：1 到 `max-rows`，**不能大于 `max-rows`**。
  - `hub.guard.max-value-chars`、`hub.guard.max-result-bytes`、`hub.guard.max-elements`：1 到 2147483647；`hub.guard.full-scan-threshold`：至少 1。
  - `hub.refresh-interval`：大于 0；`hub.audit-retention-days`：至少 1。
  - 新增的配置项：`hub.guard.max-sql-chars` 不能为负数（`0` 不限）；`hub.guard.redis-max-read-bytes` 为 0 到 1073741824（`0` 不限）；`hub.mcp-max-request-size` 大于 0。

  各项的默认值和含义见「平台配置项」。
- **初始管理员密码检查**：只在库里没有任何带密码的账号时检查，已有管理员的部署不受影响。
- **表结构迁移 V4（多账号与飞书登录）**：给 `hub_admin` 加角色、状态和飞书相关的列，已有账号迁移为「管理员」、状态按原来的 `enabled` 换算（1 为已通过，0 为已停用），然后**删除 `enabled` 列**（状态只保留 `status` 一个来源）。旧版本实例读不了没有 `enabled` 列的表，同样遵守上面的「不能滚动升级」。迁移后停用账号改在「管理员」页操作（或把 `status` 改为 `DISABLED`），见「管理后台」。未配置飞书时，登录和后台行为与升级前一致。
- **表结构迁移 V5（按人分配数据权限）**：**V5 删除了旧的授权表 `hub_grant`**，旧的「令牌 x 数据源」授权不迁移，升级后所有令牌都没有任何数据源的权限，**必须重新配置权限**（管理员在「管理员」页给账号配置，或在「令牌」页给独立令牌配置，见「按人分配数据权限」）。V5 还新增 `hub_permission` 表，给 `hub_token` 加 `admin_id`（关联账号）和 `permission_version`，给 `hub_admin` 加 `permission_version`，给 `hub_audit_log` 加 `statement_kind`、`affected_rows`、`admin_id`、`admin_name`，并删除 `hub_token` 上 V2 加的旧版本号列。旧版本实例读不了新表结构，同样遵守上面的「不能滚动升级」，回滚要连同升级前的备份一起恢复。
- **接口和角色的变化**：
  - 按令牌授权数据源的旧接口（读取和整体替换授权）已删除，改用 `GET/PUT /admin/api/permissions`（见「按人分配数据权限」的接口清单）；旧的 curl 脚本会得到 404。
  - 数据源的新增、修改、启停、测试连接和护栏设置只有「管理员」能调用（以前「成员」也可以），「成员」得到 403；「成员」只能看数据源列表和详情，只看得到、管得了自己的令牌和审计。
  - **旧管理脚本需要升级。** 数据源编辑仍将 `version` 放在请求体里，启停改为在查询参数中传同一数据源的 `version`。给账号或独立令牌新增或扩大写权限时，还需在对应的权限项中传 `datasourceVersion`。请先更新脚本，再升级服务。缺少必填版本返回 400，版本过期返回 409，详见下方[版本校验示例](#管理脚本的版本校验)。
  - 如果曾通过 API 添加 Loki、Prometheus、Tempo、SkyWalking 或 XXL-JOB 的追加脱敏规则，并用旧版管理页保存过数据源，请对照可信备份核查规则。升级会保留当前配置，之前已经丢失的规则需要重新配置。
  - 数据源新增护栏项「最大影响行数」`maxAffectedRows`，平台默认值 `hub.guard.max-affected-rows`（默认 1000），`GET /admin/api/guard/defaults` 同步多返回 `maxAffectedRows`。
- **compose 的变化**：hub 默认内存上限 1g（`HUB_MEM_LIMIT`）；多实例入口从 8080 改为 8081（`HUB_MULTI_PORT`）；停止时最多等 30 秒。见「多实例部署」「健康检查与运行」。
- **Redis 只填账号不填密码的数据源**：现在以该账号认证（以前落到 default 用户）。该账号不是 nopass 时会连接失败，请补填密码。
- **表结构迁移 V7（Redis 按 key 前缀分配权限）**：只改 `hub_permission.read_schemas` 的注释（Redis 数据源上存可查的 key 前缀），不改数据。升级后已有的 Redis 授权没有前缀，仍然不限；`list_datasources` 的 Redis 项多返回 `permission.readKeyPrefixes`。
- **Redis 值的脱敏默认开启**：升级后 Redis 数据源返回的 hash 字段、stream 字段、JSON 值和慢日志参数按脱敏规则处理（见「Redis 数据源 / 值的脱敏」），确实需要看原值的数据源在护栏设置里关掉「脱敏」。
- **表结构迁移 V8（Nacos 按 dataId 前缀分配权限）**：只改同一列的注释，不改数据。升级后已有的 Nacos 授权没有前缀，仍然不限；`list_datasources` 的 Nacos 项多返回 `permission.readDataIdPrefixes`。**行为变化**：没有把 `nacos_internal` 写进 `allowedGroups` 的 Nacos 3.x 数据源，不再能访问这个内部分组，确实需要时把它加进 `allowedGroups`。
- **表结构迁移 V9（审计查询）** 给 `hub_audit_log` 添加 `idx_request_id (request_id)` 和 `idx_admin_created (admin_id, created_at)` 两个非唯一索引，已有记录保持不变。大表建索引需要额外时间和磁盘空间，请预留升级窗口，迁移期间不要重启实例。若迁移中断，先核对 Flyway 记录和 `SHOW INDEX FROM hub_audit_log` 的结果，必要时从升级前的备份恢复。
- **表结构迁移 V2 会给审计表加索引**：新版本第一次启动时执行的迁移 V2 给 `hub_audit_log` 加三个索引，审计表很大时要多花一些时间（实测 200 万行约 4 秒），这期间不要停止或重启实例。迁移被中断时，下次启动会因 Flyway 记录了失败的 V2 而失败，需要手工处理：
  1. 执行 `flyway repair` 去掉失败记录（不装 Flyway 命令行时，等价于 `DELETE FROM flyway_schema_history WHERE version = '2' AND success = 0`）；
  2. 手工检查 V2 的语句哪些已经执行（MySQL 的 DDL 不能回滚，已执行的不会撤销）：`hub_admin.session_epoch` 列、`hub_token` 上 V2 新增的版本号列、`hub_login_failure` 表、`hub_audit_log` 的索引 `idx_user_created`、`idx_tool_created`、`idx_outcome_created`；把已经存在的删掉，再启动新版本，V2 会重新完整执行。也可以直接用升级前的备份恢复平台库后重来。
- **表结构迁移 V3（管理后台改版）**：给 `hub_audit_log` 加可空列 `request_id`（请求编号，MySQL 8 在表尾加可空列通常是 INSTANT 操作，不重建表），给 `hub_admin_log` 加索引 `idx_target (target_type, target_id, id)`（数据源详情查上次修改人用），并把 `hub_admin_log.target_type` 的注释改为「对象类型：DATASOURCE/TOKEN/ADMIN」（只改注释）。升级前的审计记录 `request_id` 为空，详情里不显示编号。V3 被中断时按上面 V2 的办法处理：`flyway repair`（或删掉 `version = '3' AND success = 0` 的记录）后，检查 `hub_audit_log.request_id` 列和 `hub_admin_log` 的 `idx_target` 索引是否已存在，把已存在的删掉再启动。
- **使用者（`/mcp` 调用方）能看到的变化**：
  - MySQL 的读写工具不再接受单个 `@` 开头的用户变量，例如 `@a` 和 `@a := 5`。传值请改用 `?` 和 `params`，查询 `@@` 系统变量不受影响。
  - MySQL 的返回格式：`tinyint(1)` 返回数值（存 5 返回 5，以前是 `true`/`false`）；`BIT(1)` 返回 0 或 1，`BIT(n)` 返回无符号整数；`DATETIME` 返回服务端原文 `2026-01-01 10:00:00`（以前带 `T`）；`YEAR` 返回字符串 `"2026"`。见 [返回值](#返回值)。
  - 号码脱敏不再保留分隔符（`0571-888866` 返回 `******66`）；默认规则新增 `tel`、`tel_no`、`user_tel` 这类列名，这些列开始被脱敏（自定义过 `hub.guard.mask-rules` 的以自定义规则为准）。见 [脱敏（MySQL、达梦）](#脱敏mysql达梦)。
  - 未授权、不存在、已停用的数据源统一提示「数据源 X 不存在、已停用或无权访问」。见 [SQL 长度和参数](#sql-长度和参数mysql达梦)。
  - 视图不再走样例查询的预检豁免，生产环境里只授权了视图的账号可能被拒。见 [执行计划预检](#执行计划预检)。
  - Redis 里不是合法 UTF-8 的值只返回长度 `<二进制 N 字节>`，二进制 key 以 `\xNN` 转义返回。见 [二进制 key 和 value](#二进制-key-和-value)。

## 环境变量

| 变量 | 必填 | 作用 |
|---|---|---|
| `HUB_DB_URL` | 是 | 平台自己的数据库 JDBC 地址，如 `jdbc:mysql://mysql:3306/mcp_hub` |
| `HUB_DB_USER`、`HUB_DB_PASSWORD` | 是 | 平台自己的数据库账号和密码 |
| `HUB_MASTER_KEY` | 是 | 加密数据源密码的主密钥，32 字节随机数的 base64，生成命令 `openssl rand -base64 32`；多实例必须相同；丢失后已保存的数据源密码无法解密 |
| `HUB_ADMIN_USER`、`HUB_ADMIN_PASSWORD` | 首次启动必填 | 首次启动时创建的初始管理员；不设置则无法登录管理接口。密码要求见「快速开始」 |
| `HUB_FEISHU_APP_ID`、`HUB_FEISHU_APP_SECRET`、`HUB_FEISHU_REDIRECT_URI` | 否 | 飞书扫码登录的应用 ID、应用密钥和回调地址。三个**都填才启用**飞书登录，都不填则只有账号密码登录；只填一部分时启动失败，日志写明缺哪个变量。回调地址要是绝对地址，形如 `https://<后台域名>/admin/api/auth/feishu/callback`，并与飞书开放平台登记的完全一致。App Secret 不进日志、不出现在任何响应里。见「飞书扫码登录」 |
| `HUB_MASTER_KEY_FILE`、`HUB_ADMIN_PASSWORD_FILE`、`HUB_DB_PASSWORD_FILE`、`HUB_FEISHU_APP_SECRET_FILE` | 否 | 从文件读取对应的密钥，与不带 `_FILE` 的同名变量二选一，见下面「用文件提供密钥」 |
| `HUB_TRUSTED_PROXIES` | 否 | 可信反向代理的地址，逗号分隔的 IP 或 CIDR，compose 里不设置时与代码默认相同，都是 `127.0.0.0/8,::1/128,10.0.0.0/8,172.16.0.0/12,192.168.0.0/16,fc00::/7`（本机和私有网段，覆盖自带的 Docker 加 nginx 部署）。只有连接地址属于这些代理时才读 `X-Forwarded-For`；格式不对时启动失败。设为空表示不信任任何代理，一律用连接地址。见「必须放在会覆盖 X-Forwarded-For 的反向代理后面」 |
| `HUB_MCP_PROTOCOL` | 否 | `MODERN`（默认，2026-07-28 协议）或 `STATELESS`（上一版无状态协议） |
| `HUB_MEM_LIMIT` | 否 | compose 里平台容器的内存上限，默认 `1g`；JVM 堆上限按它的 75% 计算 |
| `HUB_MULTI_PORT` | 否 | 多实例 compose 的入口端口，默认 `8081` |
| `USE_SYSTEM_CA_CERTS` | 否 | 设为 `1` 并把 `*.crt` 挂到容器的 `/certificates/` 时，JVM 信任这些自定义 CA，见「健康检查与运行」 |

compose 自带的 MySQL 用 `HUB_DB_USER` / `HUB_DB_PASSWORD` 创建 `mcp_hub` 库和账号，root 密码随机生成且不对外使用。

### 用文件提供密钥（`*_FILE`）

`HUB_MASTER_KEY`、`HUB_ADMIN_PASSWORD`、`HUB_DB_PASSWORD`、`HUB_FEISHU_APP_SECRET` 都可以改用文件提供（如 Docker secrets）：设置 `HUB_MASTER_KEY_FILE` 等变量为容器内的文件路径，平台读取文件内容、只去掉末尾的换行，其他字符原样保留。

- 同一个密钥同时设了普通变量和 `_FILE` 变量时，启动失败（提示「只能设置一个」）。改用文件时，删掉 compose 里对应的普通变量那一行。
- 文件读不了时启动失败，提示里带变量名和路径。compose 的 `file` 类 secrets 是绑定挂载，保留宿主机上的权限，**文件必须能被容器用户 uid 10001 读取**（如 `chown 10001` 或 `chmod 0444`）。
- 平台库密码改用文件时，自带的 mysql 服务也要同步改用 `MYSQL_PASSWORD_FILE`（官方镜像支持），与平台读同一个文件。
- `deploy/docker-compose.yml` 里有 hub 和 mysql 两个服务的注释示例（含 `HUB_FEISHU_APP_SECRET_FILE`），取消注释即可；多实例的两个实例要指向同一组文件。

## 平台配置项

下面这些配置写在 `hub-server` 的 `application.yml` 里，需要修改时用环境变量覆盖（Spring Boot 的写法：点换成下划线、去掉短横线、全部大写，如 `hub.guard.max-sql-chars` 写成 `HUB_GUARD_MAXSQLCHARS`），并把变量加到 compose 里 hub 服务的 `environment` 下。取值超出范围时启动失败，日志里写明是哪一项。

| 配置 | 默认值 | 说明 |
|---|---|---|
| `hub.guard.max-sql-chars` | `262144` | `sql` 参数的最大字符数，`0` 表示不限。超过时按护栏拒绝（规则 `PARSE_ERROR`），提示「SQL 长度 N 个字符，超过上限 M 个字符，请精简语句或分多次查询」。其他字符串参数（含数组、对象里嵌套的）固定最多 65536 个字符，超过时提示「参数 X 过长」 |
| `hub.guard.redis-max-read-bytes` | `8388608`（8 MB） | 一条 Redis 命令预计从服务端读入的字节上限，`0` 表示不限，取值 0 到 1073741824（1 GB），负数或更大的值启动失败；见「Redis 数据源」 |
| `hub.mcp-max-request-size` | `2MB` | `/mcp` 请求体上限，超过返回 413 `{"error":"请求体超过上限 2097152 字节"}`；令牌无效时仍先返回 401 |
| `hub.crypto.accept-legacy-secrets` | `true` | 是否接受升级前的旧格式密文。读到旧格式时每个数据源记一条 WARN；确认已全部迁移后可设为 `false`，此后旧格式按「需要重填密码」处理，启动迁移也不再处理这些行 |
| `hub.retire-grace` | `630s` | 停用数据源或连接相关配置变更后，旧连接池等进行中的调用结束再关闭的时长，**不能小于 620 秒** |
| `hub.idle-timeout` | `15m` | 数据源连接池空闲多久后关闭，**不能小于 620 秒** |
| `hub.refresh-interval` | `5s` | 每个实例从库里刷新数据源配置的间隔，必须大于 0 |
| `hub.audit-retention-days` | `180` | 审计保留天数，至少 1 |
| `hub.guard.sql-timeout-seconds`、`hub.guard.redis-timeout-seconds` | `10`、`5` | SQL 和其他工具组（Redis、Nacos、Loki、Kafka、Prometheus、RocketMQ、Tempo、SkyWalking、XXL-JOB）的默认超时，1 到 300 秒 |
| `hub.guard.max-rows`、`hub.guard.default-rows` | `1000`、`200` | 行数上限 1 到 10000；默认行数 1 到 `max-rows` |
| `hub.guard.max-value-chars`、`hub.guard.max-result-bytes`、`hub.guard.max-elements`、`hub.guard.full-scan-threshold` | `2000`、`262144`、`1000`、`100000` | 单字段字符数、返回总字节数、Redis 元素个数、全表扫描阈值，都至少为 1 |

620 秒的来历：一次 SQL 调用最长是预检和查询两段，各 300 秒加驱动 10 秒的网络超时余量；连接池必须等最长的调用结束才能关闭。

登录限流的阈值（同一 IP 20 次、同一「登录名 + IP」5 次、按登录名 5 次起延迟等）是固定值，不能配置，见「登录、退出与限流」。

## 第一次登录后配置数据源和令牌

下面用 `curl` 演示，`$HUB` 为平台地址。登录成功后 Cookie `hub_admin` 保存在 `cookies.txt` 里。管理接口的所有写操作（POST、PUT，包括登录）都必须带请求头 `X-Hub-Admin: 1`，否则返回 403；读操作（GET）不需要。日常使用建议直接用下面的管理后台页面。

```bash
HUB=http://localhost:8080

# 1. 登录
curl -s -c cookies.txt -X POST $HUB/admin/api/login \
  -H 'X-Hub-Admin: 1' -H 'Content-Type: application/json' \
  -d '{"username":"admin","password":"<HUB_ADMIN_PASSWORD>"}'

# 2. 查看可用的连接器（mysql、redis、dm、nacos、loki、clickhouse、kafka、prometheus、rocketmq、tempo、skywalking、xxljob）及其字段、提示、生效的护栏项（guardOverrideKeys）
curl -s -b cookies.txt $HUB/admin/api/connectors

# 3. 测试连接（可选）：返回 {"ok":true,"message":"连接成功","elapsedMs":85,"warnings":[...]}，warnings 的含义见下面「测试连接的写权限提示」
curl -s -b cookies.txt -X POST $HUB/admin/api/datasources/test \
  -H 'X-Hub-Admin: 1' -H 'Content-Type: application/json' \
  -d '{"type":"mysql","env":"dev","config":{"host":"<库地址>","port":"3306","defaultSchema":"<库名>","allowedSchemas":"<库名>","username":"<只读账号>"},"secrets":{"password":"<密码>"}}'

# 4. 新增 MySQL 数据源（env 可选 dev、test、pre、prod；prod 默认开启全表扫描预检）
curl -s -b cookies.txt -X POST $HUB/admin/api/datasources \
  -H 'X-Hub-Admin: 1' -H 'Content-Type: application/json' \
  -d '{"code":"my-mysql","name":"示例库","type":"mysql","env":"dev","remark":"",
       "config":{"host":"<库地址>","port":"3306","defaultSchema":"<库名>","allowedSchemas":"<库名>","username":"<只读账号>"},
       "secrets":{"password":"<密码>"}}'

# Redis 数据源：mode 为 standalone 或 cluster，nodes 为逗号分隔的 host:port
curl -s -b cookies.txt -X POST $HUB/admin/api/datasources \
  -H 'X-Hub-Admin: 1' -H 'Content-Type: application/json' \
  -d '{"code":"my-redis","name":"示例缓存","type":"redis","env":"dev",
       "config":{"mode":"standalone","nodes":"<地址>:6379"},"secrets":{"password":"<密码，没有就不写 secrets>"}}'

# ClickHouse 使用 HTTP(S) 端口。此例使用开启 TLS 的只读账号。
curl -s -b cookies.txt -X POST $HUB/admin/api/datasources \
  -H 'X-Hub-Admin: 1' -H 'Content-Type: application/json' \
  -d '{"code":"orders-ck","name":"订单分析库","type":"clickhouse","env":"dev",
       "config":{"host":"ck.example.com","port":"8443","tls":"true","defaultSchema":"Sales",
                 "allowedSchemas":"Sales","username":"<只读账号>"},
       "secrets":{"password":"<密码>"}}'

# 达梦数据源：defaultSchema 必填，字段说明见「达梦数据源」
curl -s -b cookies.txt -X POST $HUB/admin/api/datasources \
  -H 'X-Hub-Admin: 1' -H 'Content-Type: application/json' \
  -d '{"code":"my-dm","name":"示例达梦","type":"dm","env":"dev",
       "config":{"host":"<库地址>","port":"5236","defaultSchema":"<模式名>","allowedSchemas":"<模式名>","username":"<只读账号>"},
       "secrets":{"password":"<密码>"}}'

# Nacos 数据源：一个数据源对应一个命名空间，字段说明见「Nacos 数据源」
curl -s -b cookies.txt -X POST $HUB/admin/api/datasources \
  -H 'X-Hub-Admin: 1' -H 'Content-Type: application/json' \
  -d '{"code":"my-nacos","name":"示例配置中心","type":"nacos","env":"dev",
       "config":{"serverAddr":"http://<地址>:8848","version":"2","namespace":"<命名空间 ID，默认命名空间不填>",
                 "username":"<只读账号>","allowedGroups":"DEFAULT_GROUP"},
       "secrets":{"password":"<密码>"}}'

# Loki 数据源示例，使用单个租户和只读 Bearer 令牌
curl -s -b cookies.txt -X POST $HUB/admin/api/datasources \
  -H 'X-Hub-Admin: 1' -H 'Content-Type: application/json' \
  -d '{"code":"orders-logs","name":"订单日志","type":"loki","env":"dev",
       "config":{"baseUrl":"https://logs.example.com","tenantId":"orders","maxRangeHours":"24"},
       "secrets":{"password":"<只读令牌>"}}'

# Kafka 默认只查主题和积压，确认消息授权范围后再决定是否开启 allowMessageRead
curl -s -b cookies.txt -X POST $HUB/admin/api/datasources \
  -H 'X-Hub-Admin: 1' -H 'Content-Type: application/json' \
  -d '{"code":"orders-kafka","name":"订单事件","type":"kafka","env":"dev",
       "config":{"bootstrapServers":"kafka-1:9093,kafka-2:9093","securityProtocol":"SASL_SSL",
                 "saslMechanism":"SCRAM-SHA-512","username":"reader","allowedTopicPrefixes":"pay.order.",
                 "allowedGroupPrefixes":"worker-","allowMessageRead":"false"},
       "secrets":{"password":"<只读账号的密码>"}}'

# Prometheus 网关使用 Basic 认证。匿名访问时省略 username 和 secrets
curl -s -b cookies.txt -X POST $HUB/admin/api/datasources \
  -H 'X-Hub-Admin: 1' -H 'Content-Type: application/json' \
  -d '{"code":"metrics-prom","name":"服务指标","type":"prometheus","env":"dev",
       "config":{"baseUrl":"https://metrics.example.com","username":"reader","maxRangeHours":"24"},
       "secrets":{"password":"<只读账号的密码>"}}'

# RocketMQ 使用 NameServer 和 Broker 的原生端口，以下示例开启 TLS 与 ACL
curl -s -b cookies.txt -X POST $HUB/admin/api/datasources \
  -H 'X-Hub-Admin: 1' -H 'Content-Type: application/json' \
  -d '{"code":"orders-rmq","name":"订单消息","type":"rocketmq","env":"dev",
       "config":{"namesrvAddr":"ns1:9876,ns2:9876","useTls":"true","accessKey":"reader",
                 "allowedTopicPrefixes":"pay_order_","allowedGroupPrefixes":"worker-","allowMessageRead":"false"},
       "secrets":{"secretKey":"<只读账号的 SecretKey>"}}'

# Tempo 只读查询，按需配置租户和 Bearer 令牌
curl -s -b cookies.txt -X POST $HUB/admin/api/datasources \
  -H 'X-Hub-Admin: 1' -H 'Content-Type: application/json' \
  -d '{"code":"orders-tempo","name":"订单链路 Tempo","type":"tempo","env":"dev",
       "config":{"baseUrl":"https://traces.example.com/tempo","tenantId":"orders","maxRangeHours":"24"},
       "secrets":{"password":"<只读令牌>"}}'

# SkyWalking OAP 经 Basic 认证网关访问，时区按实际 OAP 设置
curl -s -b cookies.txt -X POST $HUB/admin/api/datasources \
  -H 'X-Hub-Admin: 1' -H 'Content-Type: application/json' \
  -d '{"code":"orders-sky","name":"订单链路 SkyWalking","type":"skywalking","env":"dev",
       "config":{"baseUrl":"https://traces.example.com/oap/graphql","username":"reader","timeZone":"UTC"},
       "secrets":{"password":"<只读密码>"}}'

# XXL-JOB 调度中心 MySQL 只读元数据
curl -s -b cookies.txt -X POST $HUB/admin/api/datasources \
  -H 'X-Hub-Admin: 1' -H 'Content-Type: application/json' \
  -d '{"code":"orders-jobs","name":"订单定时任务","type":"xxljob","env":"dev",
       "config":{"host":"jobs-db","port":"3306","database":"xxl_job","sslMode":"VERIFY_IDENTITY",
                 "username":"hub_jobs","timeZone":"Asia/Shanghai","allowedAppNamePrefixes":"pay_,order-",
                 "maxRangeHours":"24","allowHandleMessage":"false"},
       "secrets":{"password":"<只读数据库密码>"}}'

# 5. 发放令牌：返回 {token, rawToken, clientConfig}，令牌 id 在 token.id；rawToken 只显示这一次，clientConfig 是可直接复制的客户端配置
curl -s -b cookies.txt -X POST $HUB/admin/api/tokens \
  -H 'X-Hub-Admin: 1' -H 'Content-Type: application/json' \
  -d '{"userName":"张三","remark":"本地开发"}'

# 6. 给独立令牌配置数据权限（整体替换）：先读出当前权限和版本号 {"version":N,"items":[...]}，
#    再用第 4 步返回的数据源 id、第 5 步的 token.id 和权限 version 提交。成功返回 204，权限版本号随之加一。
#    SQL 数据源按「允许的语句、可查的库、可改的库、是否允许不带 WHERE」配置；Redis 可以再带 readSchemas 作为可查的 key 前缀（不带表示数据源允许的全部 key），Nacos 可以再带 readSchemas 作为可查的配置 dataId 前缀（不带表示不限）。
#    Kafka 和 RocketMQ 可用 readSchemas 限制主题前缀。XXL-JOB 用 readSchemas 限制执行器 AppName 前缀。Loki、Prometheus、Tempo 和 SkyWalking 按整个数据源授权，只填 datasourceId。
#    下面为独立令牌添加 MySQL 读取和 test 库的 UPDATE 权限。先核对数据源名称、环境、库范围和当前 version。
#    这是整体替换。令牌已有其他授权时，请将需保留的项一并放进 items。
curl -s -b cookies.txt "$HUB/admin/api/datasources/<数据源id>"
curl -s -b cookies.txt "$HUB/admin/api/permissions?subjectType=TOKEN&subjectId=<令牌id>"
curl -s -b cookies.txt -X PUT "$HUB/admin/api/permissions?subjectType=TOKEN&subjectId=<令牌id>" \
  -H 'X-Hub-Admin: 1' -H 'Content-Type: application/json' \
  -d '{"version":<权限的 version>,"items":[{"datasourceId":<数据源id>,"datasourceVersion":<数据源的 version>,
       "statements":["SELECT","SHOW","DESCRIBE","EXPLAIN","UPDATE"],
       "readSchemas":[],"writeSchemas":["test"],"allowUnconditional":false}]}'

# 7. 查审计；概况（调用数和四种结果各自的条数）用 summary，时间范围与列表同一口径
curl -s -b cookies.txt "$HUB/admin/api/audit?size=20"
# 将示例编号替换成调用报错时返回的完整请求编号，默认查最近 24 小时
curl -s -b cookies.txt "$HUB/admin/api/audit?requestId=28ecb9ec-1d96-40a3-ab6a-877e184365fb"
curl -s -b cookies.txt "$HUB/admin/api/audit/summary"
```

### 管理脚本的版本校验

`GET /admin/api/datasources/{id}` 和数据源列表都返回数据源的 `version`。编辑、启用、停用共用这个版本，配置变更后必须重新核对目标。普通编辑只改配置，不改启停状态。

| 操作 | 如何携带版本 |
|---|---|
| `PUT /admin/api/datasources/{id}` | 在请求体写入数据源的 `version` |
| `POST /admin/api/datasources/{id}/enable` 或 `/disable` | 在 URL 中附加 `?version=7`，数字取自刚核对的数据源 |
| `PUT /admin/api/permissions` | 请求体顶层的 `version` 来自同一主体的 `GET /admin/api/permissions`。新增写语句、扩大可写库范围或新允许不带 WHERE 时，每个受影响的 `items[]` 另传对应数据源的 `datasourceVersion`，类型为正整数 |

例如，核对数据源 26 的环境、名称、库范围和版本 7 后，可以执行下面的停用请求。

```bash
curl -sS -b cookies.txt "$HUB/admin/api/datasources/26"
# 确认上面读到的目标和版本后再操作
curl -sS -b cookies.txt -X POST -H 'X-Hub-Admin: 1' "$HUB/admin/api/datasources/26/disable?version=7"
```

仅新增读取权限、保持原有写范围、收窄或撤销授权时，无需 `datasourceVersion`，仍需主体权限的 `version`。令牌改关联账号也会改变权限版本。缺少必填版本返回 400，版本过期返回 409 和 `"code":"VERSION_CONFLICT"`，整次操作不生效。脚本遇到 409 应停止，重新读取并核对最新配置和授权，避免自动换成新版本重试。其他 409（如编码重复）不带该编码。

**移除已保存的可选凭据**

`PUT /admin/api/datasources/{id}` 和带 `id` 的 `POST /admin/api/datasources/test` 都接受顶层数组 `clearSecrets`。保留原凭据时省略该数组，并让相应的 `secrets` 字段留空。更改地址、账号等连接字段后，原凭据不能沿用，必须重新填写或明确清除。测试只影响本次连接，保存成功后才移除库里的值，管理日志只记「已清除」。

- Kafka 从 `SASL_SSL` 改成 `SSL` 时，删除 `config.username`，在请求体中加入 `"clearSecrets":["password"]`。
- RocketMQ 从 ACL 改成匿名时，删除 `config.accessKey`，加入 `"clearSecrets":["secretKey"]`。
- 清除的字段必须已保存、可选且允许在目标认证模式下留空。新建时请求清除、重复指定、同时提交同一项的新值和清除指令、清除必填或无法解密的凭据都会返回 400。

**测试连接的写权限提示。** MySQL 数据源测试连接成功后，如果当前没有任何人被允许写这个数据源（新增数据源时一定检查；已有人被允许写时账号有写权限是有意为之，不再检查也不提示），平台再执行一次 `SHOW GRANTS FOR CURRENT_USER()`，账号有写权限时在 `warnings` 里返回一条提示，如「账号有写权限（INSERT、UPDATE），建议改用只读账号」，管理后台显示为琥珀色提醒。只是提醒，不影响测试结果，也不阻止保存。

- 检查的权限：`ALL PRIVILEGES`、`INSERT`、`UPDATE`、`DELETE`、`CREATE`、`DROP`、`ALTER`、`INDEX`、`CREATE VIEW`、`TRIGGER`、`EVENT`、`CREATE ROUTINE`、`ALTER ROUTINE`、`CREATE USER`、`SUPER`、`FILE`，以及 `GRANT OPTION`（含 `WITH GRANT OPTION`），按这个顺序列出。列级授权也算；只对 `information_schema`、`performance_schema` 生效的授权不算，全局授权（`*.*`）、`mysql`、`sys` 库和带通配符的库名都算。
- 角色：会话里**已激活**的角色（默认角色，或开启 `activate_all_roles_on_login` 时的全部角色）会展开检查；授予了但**没有激活**的角色，其权限查不出来，不会提示。
- 这项检查单独限时 5 秒；超时、出错或被中断时结果仍是 `ok=true`、`warnings=[]`。返回里的 `elapsedMs` 只算连接和探测，不含这项检查。
- 只有 MySQL 做这项检查；达梦、ClickHouse、Redis、Nacos、Loki、Kafka、Prometheus、RocketMQ、Tempo、SkyWalking、XXL-JOB 的 `warnings` 总是空数组。连接失败时 `warnings` 也是空数组。

其他接口：`GET/PUT /admin/api/datasources/{id}`、`POST /admin/api/datasources/{id}/enable|disable?version=...`（写操作同样要带 `-H 'X-Hub-Admin: 1'`）、`GET /admin/api/tokens`、`POST /admin/api/tokens/{id}/enable|disable?revision=...`、`GET /admin/api/tools`（已注册的全部工具名，按注册顺序，审计页的工具筛选项就取自这里）。管理后台改版新增或扩展的接口：

- `GET /admin/api/me`：返回 `{id, username, displayName, role, hasPassword, feishuBound, avatar, loginAt, sessionExpiresAt}`，`displayName` 是显示名，`role` 为 `ADMIN` 或 `MEMBER`，`avatar` 是飞书头像地址（没有为 `null`），`loginAt`、`sessionExpiresAt` 是本次会话的登录时间和到期时间（ISO-8601 UTC），账号菜单里显示。
- `POST /admin/api/me/password`：修改当前管理员的密码，见「登录、退出与限流」里的「修改密码」；没有密码的账号返回 409。
- `POST /admin/api/me/feishu/unbind`：解绑自己的飞书，204；只限有密码且已绑定飞书的账号，否则 409；登录态不变。
- `GET /admin/api/admins`：账号列表（仅管理员），待审批的排在最前，每行 `{id, displayName, role, status, hasPassword, feishuBound, avatar, appliedAt}`，不含密码摘要和飞书 ID。
- `POST /admin/api/admins/{id}/approve|reject|enable|disable`（仅管理员）：通过（待审批或已拒绝的）、拒绝（待审批的）、启用（已停用的）、停用（已通过的），成功 204；状态不符、对自己操作、会让后台没有带密码的管理员时返回 409。
- `PUT /admin/api/admins/{id}/role`（仅管理员）：请求体 `{"role":"ADMIN"}` 或 `{"role":"MEMBER"}`，只能改已通过的账号，成功 204，角色不合法返回 400。
- `GET /admin/api/auth/feishu/config`、`/start`、`/callback`：飞书扫码登录，见「飞书扫码登录」。
- 以上 `/admin/api/admins/**` 的写接口和 `/me/**` 的写接口都要带 `X-Hub-Admin: 1`；`/admins` 下的接口「成员」调用得到 403。
- `GET /admin/api/audit/summary?from=&to=`：返回 `{total, success, rejected, denied, error}`。时间范围与审计列表相同（`created_at >= from AND created_at < to`）；`from`、`to` 都不传时取当天 0 点（UTC，与服务端时区无关）到现在；只传 `to` 时与列表一致，取其前 24 小时。
- `GET /admin/api/guard/defaults`：平台护栏默认值 `{defaultRows, maxRows, sqlTimeoutSeconds, redisTimeoutSeconds, fullScanThreshold, maxElements, maxValueChars, maxResultBytes, maxAffectedRows}`，取自 `hub.guard.*`；键名与数据源的护栏覆盖项不完全一致（覆盖项只有一个 `timeoutSeconds`，SQL 类连接器对应 `sqlTimeoutSeconds`，其他工具组对应 `redisTimeoutSeconds`）。执行前检查和脱敏的默认值不在这里：执行前检查按环境（生产 `REJECT`，其他 `OFF`），脱敏默认开启。
- `GET /admin/api/tokens` 每行多一个 `grantCount`（已配置权限的数据源个数，关联了账号的令牌取账号的）、`adminId` 和 `adminName`（关联的账号及其显示名，独立令牌为 `null`）；发放、编辑接口返回的行没有 `grantCount`。
- `GET /admin/api/datasources/{id}` 多一个 `updatedBy`（最近一次修改该数据源的管理员，没有操作记录时为 `null`）；列表接口不带。
- `GET /admin/api/audit` 支持按 `requestId` 精确筛选。请传带连字符的完整 UUID，忽略大小写与首尾空白，非空且格式错误返回 400。筛选仍受时间、账号和其他条件限制，默认查最近 24 小时。列表和详情 `GET /admin/api/audit/{id}` 都返回 `requestId`。
- 列表按记录主键 `id` 倒序排列。翻页时可将第一页首条记录的 `id` 作为 `maxId` 传回，列表与总数都只统计 `id <= maxId` 的记录。`maxId` 必须为正整数，重新查询时省略。

新增、修改、停用数据源后不需要重启。处理该管理请求的实例立即刷新，其他实例默认约 5 秒后生效（见「多实例部署」）。令牌的启用、停用、过期、关联账号和权限变更按请求实时查库，所有实例立即生效。

- 首次加载启用的数据源，之后每次在同一数据库快照里核对启用行和内容摘要，只重新读取、解密新增或变化的配置。删除、停用或未改版本的库外修复也会被发现。平台库读取失败时保留上次成功的快照，就绪探针报告失败，空闲连接和到期的旧连接仍会回收。
- 只改名称或备注仍递增编辑版本。同一实例连续观察到这样的变更时复用已有连接。切换连接目标、更改凭据、环境或护栏、停用后重新启用、跳过中间版本时，下一次使用会重新连接。旧连接按 `hub.retire-grace` 等待进行中的调用结束。

**请为数据源使用只读数据库账号，需要写时再单独加。** 平台自身会拦截写入和危险语句，但只读账号是最后一道防线。需要通过 `sql_execute` 写 MySQL 时，数据库账号才需要对应的 `INSERT`、`UPDATE`、`DELETE` 权限，并且只授予要改的库；没有人被允许写的数据源仍应使用只读账号（测试连接会提示，见上）。达梦、Nacos、Loki、Kafka、Prometheus、RocketMQ、Tempo、SkyWalking 和 XXL-JOB 同样建议使用只读账号。Redis 同样建议使用只读的 ACL 账号（例如 `+@read`，按需再加 `+info`、`+slowlog|get` 等，并用 `~` 限定 key 范围），不要用默认账号或带写权限的账号；`+@read` 已包含读取上限估算要用的 `MEMORY USAGE`。

MySQL、达梦和 ClickHouse 默认使用相同的列名脱敏规则，详见 [SQL 脱敏](#脱敏mysql达梦) 和 [ClickHouse 的限制](#clickhouse-的限制)。

## 按人分配数据权限

结论：权限分给「人」，不是分给令牌。每个主体在每个数据源上单独配置「允许的语句、可查的库、可改的库、是否允许不带 WHERE」；**默认没有任何权限**，只有管理员能配置；写操作只能经 `sql_execute`，`sql_query` 永远只读。

### 权限主体

- **后台账号**：权限配在账号上，关联到这个账号的令牌自动继承，账号名下所有令牌一样。账号不是已通过（`ACTIVE`）状态（停用、待审批、已拒绝或不存在）时，名下令牌的 `/mcp` 请求立即返回 401。
- **独立令牌**：不关联账号的令牌，权限直接配在令牌上，给只用 Claude、不登录后台的人用。
- 令牌关联了账号时，令牌自己的权限不生效，也不能配（`PUT /admin/api/permissions` 对这样的令牌返回 409「令牌已关联账号，请到账号上配置权限」）；管理员把令牌改关联账号（含取消关联）时，令牌自己的权限行一并删除。改关联和改权限都按请求实时查库，下一次调用立即按新权限执行，没有缓存延迟。
- 「成员」发的令牌一律关联到成员自己的账号，不能改关联；管理员发令牌时可以选「关联账号」，也可以不选（独立令牌），发完后可以随时改。
- **管理员也可以配置自己账号的权限**；「成员」不能配置任何权限（包括自己的），只能在账号菜单的「我的数据权限」里只读查看。

### 每个数据源上能配什么

| 项 | 含义 |
|---|---|
| 允许的语句 | 读类 `SELECT`、`SHOW`、`DESCRIBE`、`EXPLAIN`，写类 `INSERT`、`UPDATE`、`DELETE`；SQL 数据源至少要选一种 |
| 可查的库 | 读语句能碰的库，必须是数据源「允许访问的库」的子集；**不填表示数据源允许的全部库**；MySQL 的 `information_schema` 会按可查范围过滤。ClickHouse 直接拒绝访问系统库，库名按大小写精确匹配 |
| 可改的库 | 写语句能改的库；**选了写类语句时必填**，不填不等于全部；必须是「可查的库」的子集（可查的库不填时按数据源允许的全部库算） |
| 允许不带 WHERE 的 UPDATE、DELETE | 默认关；只有选了 `UPDATE` 或 `DELETE` 才能打开 |
| 可查系统库 | 默认关；只有数据源开启了「允许查询系统库」（仅 MySQL）才显示和保存，见下面「系统库」 |

- **Redis** 除了授权，只能设「可查的 key 前缀」（存在 `readSchemas` 里），必须落在数据源「允许访问的 key 前缀」里，区分大小写，不填表示数据源允许的全部 key，规则见下面「Redis 数据源 / key 范围」；**Nacos** 除了授权，只能设「可查的 dataId 前缀」（存在 `readSchemas` 里），区分大小写，不填表示不限，只限配置、不限服务和实例，规则见下面「Nacos 数据源 / 配置范围」；**达梦保持只读**，只能配读类语句和库，配写类语句保存时返回 400，对达梦调用 `sql_execute` 返回「该数据源不支持写操作」。
- **Loki** 按整个数据源授权，勾选后可读取该数据源覆盖的全部日志和指标。按环境或团队隔离的办法见 [Loki 数据源](#loki-数据源)。
- **Kafka** 可以按账号或令牌进一步限制主题前缀。消息读取默认关闭，消费组名称由数据源的独立前缀控制。详见 [Kafka 数据源](#kafka-数据源)。
- **RocketMQ** 按主题前缀授权，可查询队列、关联消费组及积压，消息读取默认关闭。详见 [RocketMQ 数据源](#rocketmq-数据源)。
- **Prometheus** 按整个数据源授权，包含指标、标签、告警和采集目标。详见 [Prometheus 数据源](#prometheus-数据源)。
- **Tempo 和 SkyWalking** 按整个数据源单独授权，共用 `trace_*` 工具。详见 [Tempo 与 SkyWalking 数据源](#tempo-与-skywalking-数据源)。
- **XXL-JOB** 只允许按执行器 AppName 前缀授权，任务与日志受同一范围约束。详见 [XXL-JOB 数据源](#xxl-job-数据源)。
- **系统库**（MySQL 的 `mysql`、`performance_schema`、`sys`）默认一律拒绝：里面有其他库执行过的 SQL 原文和数据库账号信息，放开就绕过了「可查的库」。确实要排查慢 SQL、锁等待时，管理员先在 MySQL 数据源上打开「允许查询系统库」，再给需要的人打开「可查系统库」，两个都开才放行：
  - 系统库不受「允许访问的库」和「可查的库」限制，也不能写进这两个名单（写了保存返回 400）；
  - 系统库始终只读，只能用读语句查：写语句里任何位置引用系统库（目标表、子查询、函数）都拒绝，防止把系统库内容复制进业务表；可改的库里写了系统库保存返回 400；
  - `information_schema.processlist`、`information_schema.innodb_trx` 仍然拒绝，查会话用 `performance_schema.threads` 或 `sys.processlist`；
  - 数据源关掉开关后，已勾的人随数据源配置刷新一起失效，抽屉里不再显示，下次保存时清掉。
- **元数据过滤**（MySQL）：数据源设了「允许访问的库」或这个人设了「可查的库」时，查 `information_schema` 只返回能看到的库（两者的交集，加上 `information_schema` 本身和对他开放的系统库），看不到其他库的库名、表名、字段、索引、外键：
  - 平台在通过全部检查后，把每个 `information_schema.表` 换成 `( SELECT * FROM information_schema.表 hub_mf WHERE COALESCE(LOWER(hub_mf.库名列), 'information_schema') IN (...) LIMIT 18446744073709551615 ) 原别名`，有多个库名列的表（如 `KEY_COLUMN_USAGE` 的外键引用库）每列都过滤；
  - 内层的 `LIMIT` 让 MySQL 先单独算出过滤后的结果，外层的条件不会作用到隐藏的行上，不能靠报错（如 `WHERE UUID_TO_BIN(schema_name)`）探出隐藏的库名；
  - 字符集、排序规则、引擎、关键字、插件等与库无关的表原样放行；`FILES`、`INNODB_*` 等把库名藏在其他列里的表，以及 `information_schema.表.列` 这种用库名限定列名的写法，受限时拒绝；
  - 受限时 `SHOW DATABASES` 拒绝，能查哪些库看 `list_datasources` 的 `permission.readSchemas`；`SHOW TABLES FROM information_schema`、`DESCRIBE information_schema.表` 这类只看元数据库自身结构的语句照常；`sql_list_tables`、`sql_describe_table` 本来就按可查的库校验；
  - 只过滤行，不过滤内容：可见库里视图、存储过程、触发器、事件的定义文本如果写了其他库名，仍会原样返回；
  - 给这个人开了「可查系统库」时，`performance_schema`、`sys`、`mysql` 里本来就有全部库的统计和 SQL 原文，元数据过滤对他实际不起作用，开之前要清楚这一点；
  - 两边都不限时不改写，与以前一样。
- **元数据过滤**（达梦）：规则同上，按能看到的模式过滤字典视图。达梦的字典视图是公共同义词，不写模式名就能查（`ALL_TABLES`、`USER_TABLES` 等），平台按名字认：
  - 登记过的 `ALL_` 视图按 `OWNER`、`TABLE_OWNER`、`R_OWNER`、`USERNAME` 等模式列过滤，子查询内层的 `LIMIT 2147483647` 作用同上；
  - `USER_` 视图受限时拒绝：它只含登录账号名下的对象、没有模式列，而一个账号可以拥有多个模式，按账号过滤挡不住它名下的其他模式；改用 `ALL_` 视图按 `OWNER` 查；
  - 没登记的 `ALL_` 视图（如 `ALL_TAB_PRIVS`）、V 视图（`VSYSOBJECTS` 等）、`INFORMATION_SCHEMA` 下的表，受限时拒绝；
  - 默认模式里名字以 `ALL_` 开头、或与登记的 `USER_` 视图同名的业务表，受限时会被当成字典视图，要写成「模式名.表名」；以 `ALL_` 开头的列名、别名一般不受影响，但写在函数参数里（如 `NVL(all_amount, 0)`）、用作函数名或 CTE 名字时受限会被拒绝，可给列加表别名限定（`t.all_amount`）；
  - 不写模式名的表按默认模式校验，这个人的可查范围不含数据源的默认模式时，查不了字典视图；
  - 没登记的 `USER_` 视图分不出是不是业务表，原样放行，会多看到登录账号名下对象的名字；
  - 只按主模式列过滤：`ALL_TAB_COLUMNS.DATA_TYPE_OWNER` 这类自定义类型所属模式的列没有登记，列的类型来自隐藏模式时，类型所属的模式名仍会出现；
  - DM8 实库已逐个执行登记视图的过滤查询。`ALL_MVIEWS` 使用模式编号 `SCHID`，平台在内部过滤时用 [SF_GET_SCHEMA_NAME_BY_ID](https://eco.dameng.com/document/dm/zh-cn/pm/sql-appendix) 还原模式名。调用方仍不能直接使用 `SF_` 系统函数。
- 保存时整体校验，任何一项不合法都不改库。ClickHouse 库名按大小写精确比较，MySQL 和达梦的授权名单只对 ASCII 字母忽略大小写。库名里不能含逗号，合计不超过 1024 个字符。
- 管理接口 `GET /admin/api/connectors` 的 `prefixRule` 给出可预先校验的授权前缀规则。Nacos、Kafka 和 RocketMQ 的管理界面与服务端共用这份规则，保存时仍由服务端校验实际范围。
- 数据源范围收窄后，`list_datasources` 只显示当前可用的库和前缀。`permission.readScopeEmpty` 为 `true` 表示没有可查的业务库或前缀，此时省略对应的读取列表，SQL 的 `writeSchemas` 为空。未限制读取范围时仍返回空数组。独立的系统库读取开关继续生效。
- 数据源设置了「允许访问的库」时从名单里选。没设置时可以手填，也可以点「从数据库读取」。管理员专用接口 `GET /admin/api/datasources/{id}/schemas` 用只读连接查询各数据库的元数据，并排除系统库。

### MCP 工具

| 工具 | 说明 |
|---|---|
| `list_datasources` | 列出调用方有权使用的数据源；SQL 数据源额外返回 `permission`（`statements`、`readSchemas`、`writeSchemas`、`allowUnconditional`、`readSystemSchemas`，`readSchemas` 为空数组表示不限。`readSystemSchemas` 只有数据源和个人都开了才是 `true`），让 AI 事先知道自己能做什么；Redis 返回 `permission.readKeyPrefixes`（可查的 key 前缀，空数组表示不限）；Nacos 返回 `permission.readDataIdPrefixes`（可查的配置 dataId 前缀，空数组表示不限）。Kafka 和 RocketMQ 返回 `permission.readTopicPrefixes`（可查主题前缀，空数组表示不限）。XXL-JOB 返回 `permission.readAppNamePrefixes`（可查的执行器前缀）。如果个人范围和数据源范围没有交集，返回 `permission.readScopeEmpty: true` 并省略相应的库或前缀列表 |
| `sql_query` | 只读：`SELECT`、`SHOW`、`DESCRIBE`、`EXPLAIN`，语句必须在调用方允许的语句里；走只读连接池 |
| `sql_execute` | 仅 MySQL 开放。执行 `INSERT`、`UPDATE`、`DELETE` 会真正修改数据，需要对应的写权限，返回 `{"affectedRows":N}`。读语句请用 `sql_query`。 |
| `sql_list_tables`、`sql_describe_table`、`sql_explain` | 看结构的辅助工具，只按「可查的库」限制，不看允许的语句；只要被授权了这个数据源就能用 |
| `redis_command`、`redis_key_info`、`nacos_*`、`loki_*`、`kafka_*`、`prometheus_*`、`rocketmq_*`、`trace_*`、`xxljob_*` | 只读，见各数据源一节 |

### 写语句的规则

- 规则编码沿用 `STATEMENT_TYPE`（语句类型不被允许，文案如「你的权限不允许 UPDATE 语句」），另有 `UNCONDITIONAL_WRITE`、`AFFECTED_ROWS`；库范围拒绝沿用 `SCHEMA_DENIED`；现有的危险写法、函数黑名单、注释、多语句、不动点等检查对写语句同样生效。
- **`INSERT` 只支持 `INSERT ... VALUES`**：`INSERT ... SELECT`、`ON DUPLICATE KEY UPDATE`、带 `WITH` 的 `INSERT`、值里带子查询都拒绝。
- **`UPDATE`、`DELETE` 只支持单表**：带 `JOIN` 的多表写法、带 `WITH` 或 `FROM` 的 `UPDATE`、`DELETE ... USING` 都拒绝；单表的 `UPDATE ... ORDER BY ... LIMIT`、`DELETE ... LIMIT` 放行。`REPLACE`、DDL（`CREATE`、`ALTER`、`DROP`、`TRUNCATE`、`RENAME`）、`LOAD DATA`、存储过程调用都不支持。
- **不带 WHERE**：`UPDATE`、`DELETE` 没有 `WHERE`、或 `WHERE` 是常量条件（`1=1`、`TRUE`、`1` 这类，以及无法判断真假的常量表达式）时，权限里没开「允许不带 WHERE」就按 `UNCONDITIONAL_WRITE` 拒绝；**`LIMIT` 不算 `WHERE`**，`DELETE FROM t LIMIT 10` 同样被拒。
- **库范围**：写入目标表写成「库名.表名」时按库名判断「可改的库」，没写库名时按数据源的默认库判断；`WHERE`、`SET` 里子查询引用的表按读处理，在「可查的库」里即可。写语句里带库名的函数调用（如 `UPDATE app.t SET a=shop.f(1) WHERE id=1`）所在的库也必须在「可改的库」里，否则按 `SCHEMA_DENIED` 拒绝（「你的权限不允许修改库 shop 的数据」）；读语句里的函数调用仍只要在「可查的库」里。
- **「可改的库」管不到的数据库行为**：不带库名的自定义函数、触发器、外键级联、可更新视图都由数据库自己执行，可能改到「可改的库」之外的数据，护栏无法识别。数据源账号不要授予 `EXECUTE` 权限，也不要授予在任何人都不该改的库上的写权限。
- **事务与影响行数**：每个 MySQL 数据源另有一个懒加载的可写连接池（第一次调用 `sql_execute` 时才创建，最多 2 个连接，随数据源停用或连接相关配置变更而退役）；`sql_query` 永远走只读连接池。写语句在事务里执行：影响行数超过「最大影响行数」（默认 1000，平台配置 `hub.guard.max-affected-rows`，数据源护栏项 `maxAffectedRows` 可覆盖）时整条回滚并以 `AFFECTED_ROWS` 拒绝，提示「匹配 N 行，超过上限 M 行，已回滚」，库里的数据不变；没超过才提交。
- **执行前预检**：`UPDATE`、`DELETE` 按数据源的「执行前检查」设置先做 `EXPLAIN`，预计扫描行数超过全表扫描阈值时按设置拒绝（规则 `FULL_SCAN`）或提示，生产环境默认拒绝；`INSERT` 不做预检。
- **超时**：沿用数据源的超时设置，超时返回「执行超时（超过 N 秒），已中断并回滚」，该连接不再复用。
- 生产库新增写语句、扩大可写库或新允许不带 WHERE 时，管理页逐个确认主体和生产库。服务端在同一事务中核对主体权限版本和涉及的数据源版本，脚本调用也必须传入版本。脚本需自行完成生产操作确认。

### 管理接口的角色

| 能力 | 管理员 | 成员 |
|---|---|---|
| 数据源的新增、编辑、启停、测试连接、护栏设置、库名候选 | 可以 | 不可以（403） |
| 查看数据源列表和详情（不含密码） | 可以 | 可以 |
| 查看令牌 | 全部 | 只看自己的 |
| 发令牌 | 给任何人，可选关联账号 | 只给自己，自动关联 |
| 编辑、停用、启用令牌 | 全部 | 只限自己的 |
| 改令牌关联的账号 | 可以 | 不可以（403） |
| 配置权限（账号的、独立令牌的） | 可以 | 不可以（403） |
| 查看权限 | 任何主体 | 只看自己的（`/me/permissions`） |
| 审计 | 全部 | 只看自己名下令牌的调用 |

- 成员访问只有管理员能调用的接口返回 403 `{"error":"FORBIDDEN","message":"需要管理员权限"}`；成员访问别人的令牌或审计详情返回 404，不暴露是否存在，也不改变任何数据。
- 审计按调用那一刻令牌关联的账号归属（记录 `adminId`、`adminName`），之后令牌改了关联也不影响历史记录；成员的审计列表、概况和详情都据此过滤。

### 接口清单

以下写接口都要带 `X-Hub-Admin: 1`：

- `GET /admin/api/permissions?subjectType=ADMIN|TOKEN&subjectId=`（仅管理员）：返回 `{version, items:[{datasourceId, statements, readSchemas, writeSchemas, allowUnconditional, readSystemSchemas}]}`，没有配置过时 `items` 为空；主体不存在返回 404，`subjectType` 不合法返回 400。
- `PUT /admin/api/permissions?subjectType=&subjectId=`（仅管理员）整体替换权限。在上述结构中，为新增或扩大写权限的项补充 `datasourceVersion`，见[管理脚本的版本校验](#管理脚本的版本校验)。成功返回 204，并记操作日志 `PERMISSION_REPLACE`（含新旧内容）。权限项不合法或缺少必填版本返回 400，版本冲突返回 409 和 `VERSION_CONFLICT`，令牌已关联账号返回 409 且不带该编码。
- `GET /admin/api/me/permissions`：当前账号自己的权限，格式同上，只读，成员也能调用。
- 管理员可用 `GET /admin/api/datasources/{id}/schemas` 按名称排序读取业务库名。已保存的凭据无法解密时，请先重填并保存。连接配置刚改动且本机尚未刷新时，请稍后重试，避免读到旧地址的库名。
- `PUT /admin/api/tokens/{id}/admin`（仅管理员）：请求体 `{"adminId":<账号id>}` 关联账号，`{"adminId":null}` 取消关联；账号必须存在且已通过；目标与当前关联相同时什么都不做；成功 204，记操作日志 `TOKEN_LINK_ADMIN`。
- `POST /admin/api/tokens`：请求体多一个可选的 `adminId`，只对管理员生效；成员发的令牌一律关联自己。
- `GET /admin/api/tokens` 的每行包含 `adminActive`。独立令牌返回 `null`，已关联的账号可用时返回 `true`，账号已停用、未通过或不存在时返回 `false`。令牌自己的开关仍由 `enabled` 表示。
- 令牌列表、创建响应的 `token` 和编辑响应包含字符串 `revision`。编辑令牌或改关联账号时，将打开窗口时的 `revision` 放在请求体里。启用、停用则将它放在查询参数中，例如 `POST /admin/api/tokens/{id}/disable?revision=...`。后台会核对令牌的使用者、备注、有效期、启停状态、关联账号和独立授权版本。最后使用时间变化不影响编辑。
- 过期的 `revision` 返回 409 和 `VERSION_CONFLICT`，保留已有设置和授权。成员已无权查看该令牌时返回 404。旧客户端可省略 `revision`，这时无法检测跨窗口修改。此功能不需要变更表结构。
- `GET /admin/api/audit`：多一个参数 `writeOnly=true`，只看写操作：`sql_execute` 的调用都算，**包括被拒绝、已回滚的**，另加执行成功的写语句；用 `sql_query` 发来的写语句被拒时不记录语句类型，**不在其中**；审计记录多 `statementKind`（语句类型）、`affectedRows`（影响行数，只有写操作有值）、`adminId`、`adminName`（调用时关联的账号，独立令牌为 `null`）。
- 工具生成审计摘要失败时，只记「审计摘要生成失败」。测试连接、读取库名以及工具调用发生内部错误时，Hub 会在对应的诊断信息中遮盖已知凭据的原文。驱动自行输出的日志和编码后的值仍需在采集端处理。
- JDBC 关闭连接、权限检查、预检和回滚的诊断只记录操作、连接池名、异常类型及可用的数据库错误码。Redis 隐藏账号或节点地址时，原始报错也不会写入连接器日志。MCP 结果序列化失败时记录请求编号、工具名和异常类型。

## 数据源的通用说明

### list_datasources 返回哪些配置

不传参数或只传 `type`、`env`、`codePrefix` 筛选时，返回原有的数据源数组。编码前缀按字面匹配，区分大小写，最长 64 个字符。数据源较多时可使用分页。

- 首次调用可传 `{"type":"mysql","codePrefix":"pay","limit":50,"compact":true}`。传入 `limit`、`cursor` 或启用 `compact` 时返回对象，`items` 只包含当前令牌可见的数据源，按编码升序排列。`limit` 取 1 至 200 的整数，分页默认 50。
- `truncated` 为 `true` 时，保留原筛选条件，将 `nextCursor` 原样传给下一页的 `cursor`。下一页从该编码之后开始。最后一页没有 `nextCursor`。每次调用重新核对权限和数据源状态，翻页期间若有变更，需从第一页重新查询才能看到游标之前的新增项。
- `compact: true` 将重复提示合并到本页的 `notices`，按每项的 `type` 查阅。其他模式下提示仍放在每项的 `notice`。

`list_datasources` 每项固定返回 `code`、`name`、`type`、`env`、`toolGroup`、`remark`，另外只返回连接器声明为公开的配置：MySQL、达梦、ClickHouse 返回 `defaultSchema`、`allowedSchemas`；Nacos 返回 `namespace`、`allowedGroups`，Loki、Prometheus、Tempo 和 SkyWalking 返回 `maxRangeHours`（未配置时为 `null`，按 24 小时执行）。Kafka 和 RocketMQ 返回 `allowedGroupPrefixes` 和 `allowMessageRead`（未配置为 `null`，默认禁止读消息），个人可见的主题范围在 `permission.readTopicPrefixes` 里。XXL-JOB 返回 `maxRangeHours` 和 `allowHandleMessage`，实际可见执行器前缀在 `permission.readAppNamePrefixes` 里。Redis 没有公开配置（数据源的 `allowedKeyPrefixes` 不直接返回，按人算好的范围在 `permission.readKeyPrefixes` 里）。连接器有提示时一并返回 `notice`（如达梦、Loki、Kafka、Prometheus、RocketMQ、Tempo、SkyWalking、XXL-JOB）。地址、账号、连接参数、密码都不返回。工具描述里的分组说明（如「sql（MySQL、达梦、ClickHouse）用 sql_* 工具」）按已注册的连接器生成。

### MySQL、达梦的主机和端口

- `host` 只能是主机名或 IPv4（ASCII 字母、数字、`.`、`-`、`_`，容器名里的下划线可以用），或带方括号的 IPv6（如 `[::1]`），首尾空格会去掉；`port` 只能是 1 到 5 位数字。
- 原因：驱动会把主机、端口里夹带的路径和查询串（如 `db:3306/other?…`）当成库名或连接参数，改写默认库、当前模式或安全参数。
- 保存时只检查必填和端口是否为数字，主机格式不在保存时检查：在表单里点「测试连接」会显示具体原因（如「主机只能是主机名、IPv4 地址或带方括号的 IPv6 地址」）；已保存的数据源经 `/mcp` 调用时只返回通用错误「数据源连接或执行失败，请联系管理员查看服务端日志（请求编号 …）」，服务端日志里是「数据源连接失败」及具体原因。

### SQL 护栏的写法限制（MySQL、达梦）

- 执行的 SQL 是从语法树重新生成、再完整检查一遍的最终形式。重新生成后含义可能变化的写法一律拒绝，提示「无法确认语句的实际执行形式」。目前已知的是**带括号的嵌套 JOIN**，如 `t1 JOIN (t2 LEFT JOIN t3 ON …) ON …`，请改成不带括号的连续 JOIN。
- MySQL 的 `PIVOT`、`UNPIVOT` 被拒绝（重新生成时会被丢掉，执行的语句与原文含义不同）。
- `SUBSTRING(… FOR (子查询))`、`LIMIT`/`OFFSET` 里的子查询、窗口范围、`FILTER` 等位置里引用的表同样按库名范围和系统库规则检查，检查不到时拒绝。
- 不带 `AS` 的列别名（`SELECT a b FROM t`）可以正常查询（此前版本的镜像里会执行失败）。
- `SELECT` 最外层 `WHERE` 中由同一种 `OR` 或 `AND` 连起来的长比较链会按组校验，保留各项顺序和占位符。混合逻辑、子查询内部和写语句仍走原有路径，复杂条件较多时建议分批查询。

### SQL 长度和参数（MySQL、达梦）

- `sql` 超过 `hub.guard.max-sql-chars`（默认 262144 个字符，`0` 表示不限）时按护栏拒绝，规则 `PARSE_ERROR`，提示「SQL 长度 N 个字符，超过上限 M 个字符，请精简语句或分多次查询」。其他字符串参数最多 65536 个字符；整个 `/mcp` 请求体最多 2 MB（`hub.mcp-max-request-size`），超过返回 413。
- `params` 只接受标量：字符串、数值、布尔或 `null`。传对象或数组时报错「参数 params 的第 N 个值只能是字符串、数值、布尔或 null，不支持对象和数组」（以前会静默得到空结果或别的值）。
- `/mcp` 对未授权、不存在、已停用的数据源统一返回「数据源 X 不存在、已停用或无权访问」，调用方无法据此判断数据源是否存在；审计里仍分别记为 DENIED（未授权）和 ERROR（不存在或已停用）。

### 返回值的整理与截断（MySQL、达梦、ClickHouse）

- 字符串按字符（Unicode 码点）计数和截断，emoji 不会被截成半个。
- 单个字段超过 `hub.guard.max-value-chars`（默认 2000 个字符）时截断为开头加「…(共 N 字符)」，并在 `warnings` 里提示「列 X 的值超过 2000 字符，已截断；需要完整内容时请用 SUBSTRING 等函数分段查询」，同一列只提示一次。这个上限只对 SELECT 生效；SHOW、DESCRIBE、EXPLAIN 和 `sql_list_tables`、`sql_describe_table` 的字段（如 `SHOW CREATE TABLE` 的建表语句）不按单字段截断，只受总量上限约束。
- SQL 读取工具按 MCP 响应中 `result` 对象序列化后的 UTF-8 字节数执行 `hub.guard.max-result-bytes`（默认 262144 字节）。列信息、行、JSON 转义、警告和截断说明都计入，MCP 外层字段不计入。只返回能放下的完整行，超限时设 `truncated: true` 并给出原因。首行或必要的元数据和提示都放不下时返回明确错误。写工具 `sql_execute` 不受此限制。
- SQL 读取工具成功响应中的文本使用和计量时相同的紧凑 JSON 格式。应用全局的 JSON 缩进或非 ASCII 转义设置不会改变这部分文本的大小。其他工具和错误响应继续沿用应用的 JSON 设置。
- `sql_describe_table` 的模式名、表名、注释、字段和索引共享同一上限。优先保留字段，并为非空的索引结果保留至少一行。查看 `columns.truncated`、`indexes.truncated` 及各自的 `truncatedReason` 判断哪部分被截断。
- MySQL 长文本和达梦 CLOB 按 Unicode 码点截取，未超过上限就原样返回。超限后继续计数，通常最多计到 1 亿个码点，若配置的单字段上限更大则以该上限为准。超过计数范围时会标明长度超过该值。二进制列（如 BLOB）只返回 `<二进制 N 字节>`，命中脱敏规则时整项遮盖。
- 已知局限：MySQL 驱动（Connector/J）流式读取时仍会把**整行**收进内存，这是驱动的限制，平台无法避免（60 MB 的字段驱动自己约分配 200 MB）。很大的字段请用 `SUBSTRING`、`LENGTH` 查询，不要整列取回。

### 脱敏（MySQL、达梦）

查询结果按**原始列名**（忽略大小写，整段匹配）套用下面的默认规则，规则在 `application.yml` 的 `hub.guard.mask-rules` 里：

| 列名规则 | 处理 |
|---|---|
| `.*(phone\|mobile).*\|(.*_)?tel(_?[0-9]+)?(_?(no\|num\|number))?(_?[0-9]+)?` | 号码（见下） |
| `.*(id_?card\|id_?no\|identity\|passport).*` | 证件号 |
| `.*e_?mail.*` | 邮箱 |
| `.*(password\|passwd\|pwd\|secret\|token).*` | 全部遮盖 |

- **邮箱**只保留单个地址的常见域名，例如 `alice@example.com` 显示为 `***@example.com`。一个字段包含多个地址、序列化的 JSON 或域名之后还有备注时，整段隐藏为 `******`。这条规则也适用于使用同一邮箱策略的消息和监控标签。
- **证件号**按 Unicode 码点保留首尾字符，其余每个码点替换为一个 `*`。不足三个码点或 SQL 字段超过字符上限时整项遮盖。
- **号码按数字个数分档**：先只取其中的数字（空格、横线、括号、`+` 等分隔符都去掉），11 位及以上保留前 3 位和后 4 位，中间是 `****`；7 到 10 位是 `******` 加最后 2 位；不足 7 位的全部遮盖为 `******`。结果**不保留分隔符**，没有数字的值（如 `unknown`）全部遮盖。例：`13812345678` → `138****5678`，`0571-888866` → `******66`，`400-820-8820` → `******20`，`+86 138 1234 5678` → `861****5678`。
- SQL 号码脱敏只统计原始值里的数字，截断提示中的长度不参与计算。字符上限为 9 时，`13812345678` 仍显示为 `138****5678`。数值列按整数取号，忽略科学计数法的指数和 `DECIMAL` 的小数补零。含非零小数、浮点数超出连续整数的安全范围或无法确认真实尾号时，整项遮盖为 `******`。需要保留前导零的号码请用字符列存储。
- **tel 列名**：命中 `tel`、`TEL`、`telno`、`tel_no`、`tel_num`、`tel_number`、`telnum`、`tel2`、`tel_2`、`tel1_no`、`user_tel`、`contact_tel2`，以及含 `phone`、`mobile` 的列名（如 `telephone`、`mobile_no`）；不命中 `tel_verified`、`tel_type`、`tel_count`、`tel_status`、`tel_area_code`、`hotel`、`hotel_name`、`intel`、`telegram`、`tell`，驼峰写法的 `userTel` 也不命中，需要时在规则里追加。
- 直接给列起别名（`SELECT phone AS p`）绕不过去，脱敏看的是原始列名。

已知局限（脱敏的定位是防止无意泄露，不防蓄意绕过；蓄意行为靠审计追查）：

- 以下写法会让原始列名丢失、规则不命中：对列做运算或函数后再起别名（如 `SELECT CONCAT(phone, '') AS p`、`SELECT phone + 0 AS p`），这是原有问题，已记录、未修；在派生表或 CTE 里起的别名（如 `SELECT p FROM (SELECT phone AS p FROM users) t`）；`UNION` 的结果列名取自第一个分支，敏感列放在后面的分支即可绕过。

## MySQL 数据源

结论先说：MySQL 支持查询和按授权执行写操作；**生产环境（`env` 为 `prod`）默认开启执行计划预检，预计全表扫描超过阈值的查询被拒绝**；`tinyint(1)`、`BIT`、时间类型按数值或服务端原文返回，不再被驱动转换。字段（`host`、`port`、`defaultSchema`、`allowedSchemas`、`allowSystemSchemas`、`username`、`password`、`jdbcParams`）见 `GET /admin/api/connectors` 或管理后台表单，主机和端口的格式见上面「MySQL、达梦的主机和端口」。

连接池会在不同调用间复用同一会话。为了避免一次调用留下的值被下一次读到，`sql_query` 和 `sql_execute` 都拒绝直接读写 MySQL 用户变量（如 `SELECT @a` 和 `SELECT @a := 5`），规则为 `DANGEROUS_SYNTAX`。可用 `SELECT ?` 配合 `params: [5]` 传值。系统变量（如 `@@session.autocommit`）、字符串中的邮箱和反引号内的列名不受此限制。

### 平台强制的驱动参数

连接地址为 `jdbc:mysql://主机:端口/默认库?connectTimeout=5000&socketTimeout=…&<jdbcParams>&<下面的强制项>`。驱动对同名参数取最后一个，所以下面这些在 `jdbcParams` 里写了也会被覆盖：

| 参数 | 平台取值 | 原因 |
|---|---|---|
| `allowMultiQueries`、`allowLoadLocalInfile`、`autoDeserialize` | `false` | 禁止多语句、读取本地文件和反序列化 |
| `allowLoadLocalInfileInPath` | 空 | 同上 |
| `readOnlyPropagatesToServer` | `true` | 只读设置下发到服务端会话 |
| `useCursorFetch` | `false` | 服务端游标会让结果集丢失原始列名，按列名的脱敏就能被别名绕过 |
| `tinyInt1isBit` | `false` | `tinyint(1)` 存 5 时驱动会读成 `true` |
| `yearIsDateType` | `false` | YEAR 2026 会被驱动读成 `2026-01-01` |
| `netTimeoutForStreamingResults` | `0` | 流式读取前后驱动各多发一条 `SET net_write_timeout`，关掉省两次往返 |
| `sessionVariables` | `max_execution_time=超时毫秒数` | 由服务端按同一超时中断查询；会覆盖 `jdbcParams` 里的 `sessionVariables` |

### 返回值

- `tinyint(1)` 返回数值（存 5 返回 5；以前是 `true`/`false`）。
- `BIT(1)` 返回 0 或 1，`BIT(n)` 返回无符号整数（如 `b'101'` 返回 5）；超过 2^53 的值以字符串返回，避免客户端丢精度。
- `DATE`、`TIME`、`DATETIME`、`TIMESTAMP`、`YEAR` 返回服务端的原文：`DATETIME` 是 `2026-01-01 10:00:00`（以前是带 `T` 的 ISO 写法），小数秒按服务端原样；`TIMESTAMP` 按数据库会话时区的文本返回，不再由驱动换算；`YEAR` 返回字符串 `"2026"`（零值返回 `"0"`）。
- **零日期**（`0000-00-00`、`0000-00-00 00:00:00`）、月份为 0 的日期（`2026-00-15`）、超过 24 小时或为负的 `TIME`（`49:00:00`、`-01:00:00`）原样返回，不再报错。驱动取值转换出错时，把驱动的原话返回给调用方。
- 读到总量上限提前停止时，平台中止并丢弃这条连接（下次查询重新建连），不再把剩余的行读完，耗时不随剩余数据量增长。

### 执行计划预检

- 护栏设置里的「执行前检查」有三档：`OFF`（不检查）、`WARN`（预计全表扫描超过阈值时照常执行，在 `warnings` 里提示）、`REJECT`（拒绝）。生产环境默认 `REJECT`，其他环境默认 `OFF`；阈值是「全表扫描阈值」（默认 10 万行）。开启时每次查询多一次 `EXPLAIN` 往返。
- **视图不再享受样例查询的豁免**：单表、不带过滤和排序的样例查询（如 `SELECT * FROM t LIMIT 10`）以前不预检，现在同样跑 `EXPLAIN`，只有执行计划确认是基表或可合并的简单视图时才放行；聚合、去重、带条件或排序的视图按普通规则判断，不能再冒充样例查询绕过预检。
- **预检本身失败**：只有 MySQL 报 1345（账号对视图的底层表没有权限，或没有 `SHOW VIEW` 权限，无法 `EXPLAIN`，查询本身却能执行）时才算预检失败：`REJECT` 下拒绝，提示「执行计划预检失败：账号无权查看执行计划或语句无法解释，请联系管理员关闭预检或授予权限」；`WARN` 下跳过预检照常执行，并在 `warnings` 里提示「执行计划预检失败（账号无权查看执行计划或语句无法解释），已跳过预检直接执行」。其他 `EXPLAIN` 报错按 SQL 本身的错误返回，与预检关闭时一致。
- 只授权了视图的账号在生产环境（`REJECT`）下会因此被拒：请授予底层表的查询权限，或把该数据源的「执行前检查」改为 `WARN` 或 `OFF`。
- 无论是否启用预检，MySQL 报取值错误（如 `DATE '2026-13-45'`，错误码 1525）或正则表达式的圆括号不匹配、缺少右方括号、字符范围无效（3691、3696、3697）时，调用方都会收到对应的修正提示。提示不包含原始参数值。

### 已知局限

- 驱动流式读取会把整行收进内存，见「返回值的整理与截断」。
- MySQL 的 `HY000` 也可能表示内部错误。未识别的错误码仍返回通用错误，管理员可按请求编号查看服务端日志。

## ClickHouse 数据源

**CK 用现有的 `/mcp` 和四个 SQL 读工具。** 在「数据源 → 新增数据源」选择 ClickHouse，填好下表的连接信息，测试通过后保存。再到账号或独立令牌的「数据权限」勾选该数据源，按需选择读类语句和可查的库。客户端可先调用 `list_datasources` 并传入 `{"type":"clickhouse"}` 获取编码。无需另起 MCP 进程。

| 后台字段 | API 字段 | 填写方法 |
|---|---|---|
| 主机 | `config.host` | 填 Hub 能访问的主机名或 IP，IPv6 加方括号。不要带协议、端口或路径。 |
| 端口 | `config.port` | 默认 `8123`。请用 [HTTP 接口](https://clickhouse.com/docs/interfaces/http) 的端口，原生 TCP 端口 `9000` 不适用。 |
| 启用 HTTPS | `config.tls` | 默认 `false`。ClickHouse Cloud 或其他 HTTPS 服务需开启，并手动填写实际 HTTPS 端口，通常为 `8443`。 |
| 默认库 | `config.defaultSchema` | 必填，表单预填 `default`。没有显式库名的表按这个库校验。 |
| 允许访问的库 | `config.allowedSchemas` | 英文逗号分隔。留空表示不额外限制业务库。库名支持中文等文字、数字、下划线及非首位的连字符。 |
| 账号、密码 | `config.username`、`secrets.password` | 使用只授予目标表或视图 `SELECT` 权限的专用账号。账号必填，密码按服务端要求填写。 |

**库名、表名区分大小写。** 例如 `Sales` 和 `sales` 可以独立授权。数据源和个人两层范围同时生效。只给某个令牌查询 `Sales` 时，权限项可写 `{"datasourceId":123,"statements":["SELECT"],"readSchemas":["Sales"]}`，其中 ID 换成实际值。授权接口会整体替换该主体的权限，记得一并保留其他数据源的授权。

假设数据源编码为 `orders-ck`，下面列的是 MCP 工具的 `arguments`，可用自己的库表名替换示例。

| 工具 | 调用参数 |
|---|---|
| `sql_list_tables` | `{"datasource":"orders-ck","schema":"Sales","pattern":"ord%"}` |
| `sql_describe_table` | `{"datasource":"orders-ck","table":"Sales.orders"}` |
| `sql_query` | `{"datasource":"orders-ck","sql":"SELECT id, amount FROM Sales.orders WHERE id >= ? ORDER BY id LIMIT 10","params":[248]}` |
| `sql_explain` | `{"datasource":"orders-ck","sql":"SELECT id FROM Sales.orders WHERE id = 42"}` |

### ClickHouse 的限制

- 连接器使用 [官方 JDBC 驱动](https://clickhouse.com/docs/integrations/language-clients/java/jdbc)，请求固定携带 [`readonly=1`](https://clickhouse.com/docs/operations/settings/permissions-for-queries)。每条新连接都会核对服务端的实际默认库和只读状态，不一致时拒绝使用。不开放 `sql_execute`、自定义 JDBC 参数或系统库开关。建议数据库账号也设置只读，并限制可用的视图、字典和外部资源。
- `sql_query` 支持单条 `SELECT`、`EXPLAIN SELECT`、`SHOW TABLES`、`DESCRIBE`。只有两层库范围都不限时才允许 `SHOW DATABASES`。表引擎支持时可使用 `FINAL`、`PREWHERE`。部分 ClickHouse 扩展语法无法通过 SQL 解析器复核。
- 禁止直接查询 `system` 和 `information_schema`。查表和字段的工具先校验库范围，再通过固定的元数据查询读取表引擎、字段、注释、主键、排序键和分区键。能读取 [跳数索引元数据](https://clickhouse.com/docs/reference/system-tables/data_skipping_indices) 时还会列出索引名称、类型、表达式和粒度。账号权限或数据库版本不支持时，仍返回基础表结构并在 `warnings` 提示，无需为此额外授权。
- 拒绝 `SETTINGS`、`FORMAT`、`LIMIT BY`、直接以表名作为 `IN` 右值和外部表函数。需要读另一张表时，使用显式子查询。表函数只允许 `numbers`、`numbers_mt`、`generate_series`。
- **不做全表扫描预检。** 返回行数、结果大小和客户端超时限制不能保证服务端立即停止扫描。请在 ClickHouse 上为账号配置执行时间、读取量和内存限制。处理 SELECT 中的数组和嵌套值时，Hub 逐项编码并保留截断所需的前缀。为准确提示原长度，仍需遍历完整值。驱动可能预先将大字段和数组读入内存，查询时建议选取所需字段和时间范围。
- `Decimal` 和超出安全范围的大整数以字符串返回，`Array`、`Tuple`、`Map` 返回 JSON 文本，超长时按单个字段截断并提示。脱敏沿用平台列名规则，直接起别名时也检查来源列。复杂表达式、多层重命名、集合运算和嵌套字段不保证识别，敏感数据应在数据库侧用权限或安全视图隔离。

## 达梦数据源

达梦 DM8 复用 `sql_*` 的读工具，不支持 `sql_execute`。**不做执行计划预检，没有会话级执行时间上限。请使用只读账号，并请 DBA 配置资源限制。** 实库测试覆盖范围和复测方法见[达梦实库验证](#达梦实库验证)。

### 字段

| 字段 | 说明 |
|---|---|
| `host` | 必填。格式限制见上面「MySQL、达梦的主机和端口」 |
| `port` | 默认 `5236`，只能是数字 |
| `defaultSchema`（默认模式） | **必填**。连接后的当前模式，不写模式名的表按它校验。只能由 ASCII 字母、数字、`_`、`$`、`#` 组成，以字母或 `_` 开头，最长 128 个字符（中文模式名不支持）；区分大小写，不加引号建的模式名是大写 |
| `allowedSchemas`（允许访问的模式） | 逗号分隔；不填则账号能看到的业务模式都可查，系统模式始终拒绝 |
| `username` | 必填，请使用只读账号 |
| `password` | 密文保存 |
| `jdbcParams`（连接参数） | 追加到 JDBC URL 的查询串，如 `appName=mcp-hub` |

默认模式、主机格式不对时，保存不会报错，在表单里点「测试连接」会显示具体原因；已保存的数据源经 `/mcp` 调用时，调用方和审计里只有通用错误「数据源连接或执行失败，请联系管理员查看服务端日志（请求编号 …）」，管理员按请求编号（审计详情里也有这个编号）在服务端日志里查到的是「数据源连接失败」及具体原因。

### 平台强制的驱动参数

连接地址为 `jdbc:dm://主机:端口?connectTimeout=5000&<jdbcParams>&schema=<默认模式>&socketTimeout=…&columnLabelFirst=false&compatibleMode=off&quoteReplace=0`。驱动对同名参数取最后一个（参数名不分大小写，别名也会归到同一个参数），所以后面这几项在 `jdbcParams` 里写了也会被覆盖：

| 参数 | 平台取值 | 原因 |
|---|---|---|
| `schema` | 默认模式 | 当前模式必须与护栏校验用的默认模式一致 |
| `socketTimeout` | （语句超时 + 10 秒）× 1000 毫秒 | 数据库无响应时连接不会一直挂住 |
| `columnLabelFirst` | `false` | 驱动默认按别名报列名，`SELECT phone AS p` 就能绕过按原列名的脱敏 |
| `compatibleMode` | `off` | Oracle 兼容模式下驱动的只读设置只改本地标志，不在服务端把会话设为只读 |
| `quoteReplace` | `0` | 开启后双引号会被改成单引号，执行的 SQL 与护栏检查过的不同 |

`connectTimeout` 放在 `jdbcParams` 之前，可以自己调整。`jdbcParams` 视为管理员的可信输入：驱动按 `&` 拆分参数、不做 URL 解码，里面写的 `user=`、`password=` 会覆盖账号密码，`logDir` 一类参数会让驱动在服务器上写文件；它属于连接地址字段，修改后必须重新填写密码。只填确实需要的参数。

### 行为

- 只允许 `SELECT` 和 `EXPLAIN SELECT`；权限里只能配读类语句，`sql_execute` 返回「该数据源不支持写操作」。达梦没有 `SHOW`、`DESCRIBE`，看表结构用 `sql_list_tables`、`sql_describe_table`。
- **不做执行计划预检**：即使环境是生产，达梦数据源的全表扫描预检也强制关闭。管理后台表单和 `list_datasources` 都会显示「达梦数据源不做执行计划预检，请使用只读账号并控制超时」。
- **没有会话级执行时间上限**：驱动里找不到类似 MySQL `max_execution_time` 的参数。平台只设置语句级的 `queryTimeout`（随执行请求发给服务端）和网络读写超时；建议 DBA 用达梦的用户资源限制给这个账号设上限。
- 连接池以只读方式打开，驱动会在服务端把会话设为只读，见[达梦实库验证](#达梦实库验证)。请同时限制数据库账号权限。
- 行数、超时、返回大小、脱敏规则与 MySQL 相同。
- 超时提示与 MySQL 一致：「查询超时（超过 N 秒），已中断」。驱动报的权限错误、认证错误以及未核实含义的错误一律返回通用错误；无效的表名、列名、语法错误、数据转换错误原样返回。

### 护栏规则

以下规则不论写不写模式名、加不加引号、大小写如何都生效：

- **系统模式**一律拒绝：`SYS`、`SYSDBA`、`SYSAUDITOR`、`SYSSSO`、`CTISYS`、`SYSJOB`、`SYSSTAT`。
- **系统表和视图**按表名拒绝，不看在哪个模式下：名字含 `$` 的（`V$`、`GV$`、`V_$`、`X$` 等动态视图，以及业务表里带 `$` 的名字）；`DBA_` 开头的字典视图；`sys` 后面直接跟字母或数字的名字（`SYSOBJECTS`、`SYSUSERS` 等，业务表 `sysconfig` 也会被拒，`sys_user` 不受影响）。`ALL_`、`USER_` 开头的字典视图允许。
- **同名 CTE**：CTE 的名字或表名命中上面的系统表规则时同样拒绝，不能用 `WITH v$sessions AS (…)` 遮住系统视图。
- **函数黑名单**：`SLEEP`、`BFILENAME`，以及 `DBMS_`、`UTL_`、`SP_`、`SF_`、`FILE_` 开头的函数和包（如 `DBMS_LOCK.SLEEP`）。达梦允许不写括号调用无参函数，所以不带括号的引用也会拒绝：前缀是 `DBMS_`、`UTL_` 的引用（如 `DBMS_RANDOM.VALUE`），以及名字以 `SP_`、`SF_` 开头的引用（如 `SF_GET_SYSTEM_PATH`）。**代价：以 `sp_`、`sf_` 开头的业务列名也会被拒绝**（如 `SELECT sp_code FROM t`）；表名和别名不受影响（`FROM sp_order` 可以），`file_name` 这类列名也不受影响。
- **`NEXTVAL`**：取序列的下一个值会推进序列，等同写入，一律拒绝；`CURRVAL` 允许。
- **限定名的前缀按模式校验**：表达式里的 `x.y`，如果 `x` 不是当前查询里可见的表、别名或 CTE，就把 `x` 当作模式名，必须在允许访问的模式内；三段式 `a.b.c` 的 `a` 一律是模式名。代价：`SELECT seq.CURRVAL FROM DUAL` 会被拒（`seq` 被当成模式），请写成 `<模式>.seq.CURRVAL`。
- **同义词**：允许访问的模式里如果有指向系统对象的同义词或视图，护栏无法识别，只能靠账号权限约束。

### 被拒绝或会被改写的写法

- 带括号的嵌套 JOIN 被拒绝，请改成不带括号的连续 JOIN。
- 不带括号的 `… MINUS … ORDER BY …` 或 `… MINUS … LIMIT n` 被拒绝（通用语法会把末尾的 ORDER BY、LIMIT 绑到右侧分支上），提示「请把集合运算放进括号后再写」，如 `(SELECT … MINUS SELECT …) ORDER BY a LIMIT 10`。`MINUS ALL`、`MINUS DISTINCT` 同样处理；写在括号、CTE、`IN (…)` 等子查询里的集合运算也逐层检查。`UNION`、`INTERSECT`、`EXCEPT` 末尾的 ORDER BY、LIMIT 作用于整个结果，可以照常写。
- **集合运算不注入 `LIMIT`**：`UNION`、`MINUS` 等集合运算按原文执行，行数上限由驱动层（`setMaxRows`）控制，返回里同样标明自动限行或已截断；没写 LIMIT 时数据库端仍可能算出完整结果。集合运算自身和括号外都写了 LIMIT 时按较小的那个计算。
- 带相关引用的 `LATERAL`（如 `FROM t o, LATERAL (SELECT o.id …)`）被拒绝。
- 通用语法不认得的写法按解析失败拒绝：`CONNECT BY`、闪回查询（`AS OF`）、`SAMPLE`、数据库链接（`t@link`）、`TOP`、`FETCH … PERCENT`、`CURSOR(…)` 等。
- 会被改写或拒绝的写法（通用语法与达梦语法不一致，请避免）：
  - `t PARTITION (p1)` 会被改写成 `t AS PARTITION (p1)`；
  - `#` 不当注释，`SELECT 1 FROM DUAL # 注释` 解析失败；
  - 带转义双引号的标识符 `"a""b"` 被拒绝；
  - `q'[…]'` 字符串、`X'41'`、`b'101'` 会被改写成「标识符 + 别名」（如 `q AS "[x]"`），结果不是原意；
  - 优化器提示 `/*+ … */` 会被丢掉（执行的 SQL 不保留注释）；加锁读（`FOR UPDATE [NOWAIT]`）一律拒绝，单独写的 `NOWAIT` 会被当成表别名，不起作用。
- `sql_list_tables`、`sql_describe_table` 的模式名、表名和 LIKE 模式按达梦的规则处理大小写：**不加引号的名字折成大写**（只折 ASCII 字母），加双引号的去掉引号原样使用（`""` 还原为 `"`）。所以 `users` 和 `USERS` 查的都是 `USERS`；名字含小写字母（建表时加了引号）时要写成 `"MySchema"`。查不到时，`sql_list_tables` 在 `warnings` 里、`sql_describe_table` 在错误里附上提示「达梦里不加引号的名字是大写，查找时已按大写处理；名字含小写字母时请加双引号，如 "MySchema"」。数据源配置里的默认模式原样使用，不折叠。

### 达梦实库验证

在独占的 DM8 ARM64 实例（rev288894，UTF-8，区分大小写）上使用 DmJdbcDriver11 8.1.5.45 验证了以下行为。

- 连接探测、只读会话拒绝写入、`LIMIT n` 与 `LIMIT m, n` 分页、原始列名脱敏及元数据名称大小写处理。
- 登记的字典视图过滤，包含跨模式的外键和物化视图。测试只给调用方一个模式，另一个模式的数据不可见。
- `setQueryTimeout` 到期时该实例返回 `-608`，连接器也兼容 `-7049`。已验证超时后可继续查询。通过 `SESSID()` 核对了提前截断和首行超限后复用原会话。
- 真实 CLOB 的中文及 emoji 读写、1999 至 2001 个码点的截断边界、跨缓冲区读取、证件号首尾字符脱敏、BLOB 字节数、带转义符的结果上限、表结构总预算和短字段上限下的手机号尾号。

不同达梦版本、账号权限和兼容模式可能影响行为。上述测试不衡量驱动的网络预取量，也无法保证取数阶段单独受语句超时约束。TEXT、LONGVARCHAR 等大字段可能被驱动整段读入内存，请按需截取。

**只在可销毁的独立实例运行。** 测试会删除并重建 `HUB_IT` 和 `HUB_IT_SECRET`，写入十万行测试数据。账号需要创建和删除测试模式、表、索引及物化视图的权限。不要指向业务库。使用达梦官方发行的容器镜像时，先确认架构、授权和字符集，并将测试端口限制在本机。

```bash
export HUB_DM_TEST_URL='jdbc:dm://127.0.0.1:<独占测试实例端口>'
export HUB_DM_TEST_USER='<测试账号>'
read -r -s HUB_DM_TEST_PASSWORD
export HUB_DM_TEST_PASSWORD
./mvnw -pl hub-connector-dm -am verify
unset HUB_DM_TEST_URL HUB_DM_TEST_USER HUB_DM_TEST_PASSWORD
```

## Redis 数据源

结论先说：Redis 只开放只读命令（白名单）；hash 字段、stream 字段和 JSON 格式的值按名字脱敏（规则与 MySQL 的列名规则相同）；**一条命令预计读入超过 8 MB（`hub.guard.redis-max-read-bytes`）时执行前就拒绝，估算漏掉的由连接层兜底中止**；二进制 key 以 `\xNN` 转义返回、可以原样传回去读，二进制 value 只返回长度；请使用只读的 ACL 账号。

### 字段

| 字段 | 说明 |
|---|---|
| `mode`（部署模式） | `standalone`（默认）或 `cluster` |
| `nodes`（节点地址） | 必填。`host:port`，多个用逗号分隔；单机模式只用第一个，集群填若干个种子节点 |
| `username`、`password` | ACL 账号和密码。**只填账号、不填密码时以该账号认证**（适用于 `nopass` 账号；以前会落到 default 用户） |
| `database`（库编号） | 默认 0，仅单机模式有效 |
| `tls`（启用 TLS） | 默认关闭 |
| `tlsCaCert`（TLS CA 证书） | 服务端证书由私有 CA 签发时粘贴 PEM 格式的 CA 证书，可多段，粘到单行输入框里（换行变成空格）也能识别；留空使用 JVM 默认信任库。不支持关闭证书校验 |
| `tlsVerifyHostname`（校验主机名） | 默认开启：证书里的主机名或 IP 必须与节点地址一致；关闭后仍校验证书链 |
| `allowedKeyPrefixes`（允许访问的 key 前缀） | 逗号分隔，如 `cache:,order:`；区分大小写，两端空白会去掉；二进制字节、要保留的空格、逗号写成 `\xNN`（如 `\x20`、`\x2C`，与 key 参数同一规则）；留空不限。不返回给调用方。见下面「key 范围」 |

`mode`、`nodes`、`username`、`tls`、`tlsCaCert`、`tlsVerifyHostname` 属于连接地址，修改后不能沿用已保存的密码。需要认证时重新填写，取消认证时请勾选清除密码。

**启用 TLS 时，关闭主机名校验必须同时填写 CA 证书**，否则保存和测试连接都返回 400「关闭主机名校验时必须填写 TLS CA 证书，否则任何公共 CA 签发的证书都会被接受」。升级前已保存的「启用 TLS、关闭主机名校验、没填 CA」的数据源仍能打开，服务端日志会打 WARN，建议补填 CA 证书；补填之前修改并保存这个数据源会被拒绝。CA 证书无法解析时打不开。`tls` 关闭时不检查、也不解析这两个字段。

### key 范围

- 数据源设了「允许访问的 key 前缀」，或者这个人设了「可查的 key 前缀」时，key 要同时以两边各自的某个前缀开头才能访问（哪边没设就不看哪边），按原始字节比较，区分大小写。两边的前缀写法规则相同（`\xNN` 解码、两端空白去掉）；保存个人前缀时也按解码后的字节判断是否落在数据源的前缀里。
- `list_datasources` 的 `permission.readKeyPrefixes` 是两边的交集。个人前缀比数据源的细就报个人的，数据源后来收窄了就报收窄后的。如果两边完全不重叠，返回 `{"readScopeEmpty":true}`。
- 每条命令 key 位置上的参数（`GET`、`MGET`、`HGETALL`、`MEMORY USAGE`、`OBJECT` 等，`redis_key_info` 的 key 也一样）有一个不在范围内就整条拒绝，规则 `KEY_DENIED`。这项检查在元素个数、内存估算之前做，范围外的 key 连大小也探不到。
- `SCAN` 只返回范围内的 key，游标照常前进，所以有的页可能是空的，`MATCH` 里带上前缀能少扫很多空页；集群模式同样过滤。
- `SLOWLOG GET` 拒绝：慢日志里有其他客户端执行过的完整命令，包括范围外的 key 和值。`SLOWLOG LEN`、`INFO`、`DBSIZE`、`CLUSTER INFO` 照常，它们只带出总数和统计。
- Redis 自己的 ACL（`~` 限定 key 范围）仍然建议配上：平台的前缀限制按人区分，ACL 是整个数据源账号的最后一道防线。

### 读取上限

- **执行前估算**：预计读入超过 `hub.guard.redis-max-read-bytes`（默认 8388608 即 8 MB，`0` 表示不限，最大 1 GB）的命令直接拒绝，规则 `VALUE_TOO_LARGE`，提示「… 预计从 Redis 读入 N 字节，超过读取上限 M 字节；」加替代做法（如 GETRANGE、HSCAN、缩小范围）。估算方式：`HGET`、`HMGET`、`MGET` 用 `HSTRLEN`、`STRLEN` 精确计算；`HGETALL`、`HKEYS`、`HVALS`、`SMEMBERS` 用 `MEMORY USAGE … SAMPLES 0` 逐个元素统计；`LRANGE`、`ZRANGE` 系列、`XRANGE` 系列、`*SCAN`、随机取元素等按 `MEMORY USAGE` 抽样后按比例估算。`MEMORY USAGE` 命令本身不可用（无权限、被禁用）时只靠元素个数上限。这些命令执行前多 1～2 次往返。它与 `max-result-bytes`（返回给调用方的量，默认 256 KB）不同：这里防的是读进平台内存的量。
- **连接层兜底**：单次回复超过读取上限的 1.25 倍（25% 余量）时，平台边读边丢弃超出的部分并中止这次调用，提示「结果超过读取上限，已中止：本次回复超过 N 字节（读取上限 M 字节加 25% 余量，数组按每个元素 32 字节计）；请缩小范围后重试」。计算方式是 bulk 的字节数加上数组元素个数 × 32 字节，所以元素特别多的数组（包括大量空元素）也会被中止。连接不断开，其他调用不受影响；但服务端仍会把整条回复发完，网络流量和耗时还在，调用可能先超时。
- **XINFO**：`XINFO GROUPS`、`XINFO CONSUMERS` 在消费组或消费者个数超过 `max-elements`（默认 1000）时以 `TOO_MANY_ELEMENTS` 拒绝，执行前多一次 `XINFO STREAM` 或 `XINFO GROUPS` 查询；`XINFO STREAM` 因最后一条消息太大被中止时，跳过消费组个数的检查。
- **GET 只读开头一段**：值超过约 `max-value-chars` × 4 字节（默认 8000）时，返回前 2000 个字符加「…(共 N 字节)」；要看后面的内容用 `GETRANGE` 分段读。
- `redis_key_info` 的预览超过读取上限时，类型、TTL、内存、大小照常返回，预览显示「预览已跳过：原因」。
- 不带参数的 `INFO`、`SLOWLOG GET`、`CLUSTER INFO` 的文本不按单字段 2000 字符截断，只受 `max-result-bytes` 约束，超过时截断并提示「…(结果过大，已截断)」。

### 值的脱敏

- 规则与 MySQL、达梦的列名规则相同（`hub.guard.mask-rules`，见「脱敏（MySQL、达梦）」），数据源的护栏设置里可以关掉或追加规则。Redis 的值本身没有列名，按以下名字判断：
  - **hash 字段名**：`HGET`、`HMGET`、`HGETALL`、`HSCAN`、`HRANDFIELD … WITHVALUES` 返回的值按字段名脱敏，如字段 `phone` 的值 `13812345678` 返回 `138****5678`，字段 `user_token` 的值全部遮盖；`HVALS` 的回复里没有字段名，开着脱敏时平台改按 `HGETALL` 取，脱敏后只返回值。
  - **stream 消息字段名**：`XRANGE`、`XREVRANGE` 和 `XINFO STREAM` 的首尾消息，按字段名脱敏。
  - **JSON 属性名**：值去掉开头空白（含 BOM、不换行空格）后以 `{`、`[` 或 `"` 开头时按 JSON 解析，属性名命中规则的值在原文上替换，其余内容和格式不变；不论值来自 `GET`、`MGET`、`LRANGE`、集合、有序集合还是 hash 字段。敏感属性下的对象、数组整体按它的规则遮（如 `"token": {"expire": 3600}` 里的 `expire` 也遮），里面的值自己的名字命中别的规则时按自己的；hash 字段名命中规则、值又是 JSON 时同样处理（如字段 `email_info` 的值里 `phone` 按手机号遮，其余按邮箱遮）。字符串里又是一段 JSON 的（序列化了两次），解开后同样处理。兼容单引号、不带引号的属性名、尾逗号、注释和字符串里的换行。
  - **慢日志**：`SLOWLOG GET` 里其他客户端命令的参数看不出名字，命令名和第一个参数（通常是 key）之后的参数一律换成 `******`。
- `GET` 只读开头一段时，截断处不完整的那一项如果是敏感值就整项丢掉，半截的敏感值不会露出；是不敏感的普通字符串就保留已读到的部分，末尾照常说明「…(共 N 字节)」。中途格式有误的 JSON（包括第一个属性的值就写坏了，如 Python 字典的 `True`）从出错处丢掉，并说明「JSON 格式有误」；从头就不像 JSON 的（如 `{name}您好`）原样返回。
- **JSON 值只能从开头读**：开着脱敏时，`GETRANGE` 的起点不是 0 且值是 JSON，以 `COMMAND_DENIED` 拒绝（中间一段无法按属性名脱敏），请用 `GET` 或 `GETRANGE key 0 终点`；不是 JSON 的值照常分段读。所以开着脱敏时，超过 `GET` 读取长度的 JSON 后面部分看不到，确实需要时在数据源上关掉脱敏。
- 已知局限（脱敏是防止无意泄露，不防蓄意绕过）：
  - 没有名字可依据的值不处理，如 key `user:13800000000:phone` 直接存的手机号、集合成员里的手机号；
  - 按值查找的命令可以确认某个值是否存在，如 `SISMEMBER`、`LPOS`、`ZSCORE`；
  - 读到边界处被截断的数字按截断后的数字脱敏，可能多露出一两位。

### 二进制 key 和 value

- **key**：合法 UTF-8 的可打印字符原样返回；控制字符和不是合法 UTF-8 的字节写成 `\xNN`（大写十六进制），key 里的反斜杠写成 `\\`。如 JDK 序列化的 key 返回为 `\xAC\xED\x00\x05t\x00\x03abc`。
- 作为参数传入的 key（命令的 key 位置）和 `SCAN` 的 `MATCH` 按同一规则解码：`\xNN` 还原成字节，`\\` 还原成一个反斜杠，不构成转义的反斜杠按字面保留。所以返回的 key 可以原样传回去读；真实 key 里含有 `\x41` 这几个字符时要写成 `\\x41`。
- **SCAN 的 MATCH 要再转义一层**：MATCH 先按上面的规则解码，再交给 Redis 做通配匹配，而通配里的反斜杠本身又是转义符。要匹配 key 里的一个字面反斜杠，MATCH 里要写 4 个反斜杠（写进 JSON 字符串是 8 个）；`\xNN` 在通配之前就已经还原成原始字节，如 `\xAC\xED*` 能扫出 JDK 序列化的 key。`HSCAN` 等的 MATCH、字段名、成员不解码，按普通文本发送。
- 上面说的都是参数的实际文本；写进 JSON 字符串时，每个反斜杠还要再写成两个（如 `"\\xAC\\xED*"`）。
- **value**：是合法 UTF-8 时按文本返回，否则只返回长度 `<二进制 N 字节>`，不返回内容。

### 集群

- `MGET`、`EXISTS` 跨槽位时按槽位拆分后分别发送，再按原顺序合并（MGET）或求和（EXISTS），不再报 CROSSSLOT。
- 主节点切换后，`SCAN` 在拓扑刷新后恢复（集群客户端每 60 秒定期刷新，并在节点变化时自动刷新）。切换过程中，可扫描的主节点没有覆盖全部 16384 个槽位时 `SCAN` 报错「集群拓扑变化中（覆盖 X/16384 槽位），请稍后从 0 重新扫描」，不会静默返回不完整的结果；切换前拿到的游标如果指向已经下线的节点，会报「游标无效，请原样传回上一次返回的游标」，此时从 0 重新扫描。

### 其他行为

- 白名单新增 `ZREVRANGEBYLEX`、`ZRANDMEMBER`、`EXPIRETIME`、`PEXPIRETIME`、`XINFO CONSUMERS`、`CLUSTER INFO`。选项按命令检查，不认识或重复的选项以 `COMMAND_DENIED`「不支持的选项」拒绝。
- 一次 `redis_command`、`redis_key_info` 调用内的所有命令共用一个超时（以前每条命令各自计时），与 Nacos 一致。

### 已知局限

- 集合按 `MEMORY USAGE` 抽样估算的部分读取（如 `LRANGE` 一段），在元素大小差异很大时可能低估，由连接层兜底中止。
- 连接层兜底只防内存，不减少网络传输：超大回复仍要从服务端传完再丢弃。
- 集群 `SCAN` 如果恰好在同一次扫描的两页之间发生拓扑变化，仍可能漏扫个别 key。
- 库里某个值的字节恰好等于平台内部的哨兵值时，会被误报为超过读取上限（概率可以忽略）。

## Nacos 数据源

结论先说：Nacos 数据源提供四个只读工具，查看配置和服务实例；**一个数据源对应 Nacos 集群上的一个命名空间**；配置内容和实例元数据按键名脱敏后返回，脱敏是防止无意泄露，不防蓄意绕过；建议配置 `allowedGroups`；Nacos 3.x 的内部分组 `nacos_internal` 只有写进 `allowedGroups` 才能访问；请使用只读账号。

### 字段

| 字段 | 说明 |
|---|---|
| `serverAddr`（服务地址） | 必填。如 `http://10.0.0.5:8848`；多个用逗号分隔，按顺序故障转移。每项格式为 `[http://或https://]主机[:端口][/]`，不写协议按 `http`，不写端口按 `8848`；主机是主机名、IPv4 或带方括号的 IPv6；不能带账号、路径、查询串。**主机名不能含下划线**：平台用 JDK 自带的 HTTP 客户端，它不接受带下划线的主机名，请改用 IP 或不含下划线的域名 |
| `contextPath`（上下文路径） | 默认 `/nacos`，部署在根路径时填 `/`（留空会按默认的 `/nacos`）。自动补开头的 `/`、去掉末尾的 `/`；每段只能含字母、数字、`.`、`_`、`-`，不能是 `.` 或 `..` |
| `version`（服务端版本） | 下拉选择 `2`（Nacos 2.x，默认）或 `3`（Nacos 3.x），决定调用哪套接口 |
| `namespace`（命名空间） | 命名空间 ID，留空为默认命名空间。Nacos 2.x 上填 `public` 等同于留空（按默认命名空间查询；以前会得到空的配置列表），3.x 原样使用 |
| `username`、`password` | 服务端开启鉴权时填写，建议使用只读账号（Nacos 权限控制里只给 `r` 权限）；未开启鉴权留空 |
| `allowedGroups`（允许访问的分组） | 逗号分隔；填了就只能访问这些分组，留空不限制 |
| `extraSecretKeys`（额外脱敏键名） | 在默认规则之外追加的键名正则，逗号分隔，用法见下面「脱敏」 |

地址、contextPath、版本或额外脱敏键名的正则不合法时，「测试连接」会显示具体原因；测试连接会实际查一页配置，地址、账号和权限一起验证。

### 鉴权、超时与错误

- 配了账号时先登录拿令牌，缓存到过期前 1 分钟；没配账号时不登录。
- 业务请求返回 401 时重新登录一次再重试，仍是 401 返回通用错误。
- **403 只重登一次**：返回 403 时重新登录一次再重试，仍是 403 就返回「账号无权访问该命名空间或资源」（测试连接显示「Nacos 探活失败：账号无权访问该命名空间或资源」），并记住这个令牌：令牌更换之前，再收到 403 直接返回这句话，不再反复登录。代价：Nacos 对失效的令牌（如服务端重启后换了签名密钥）也可能返回 403，这时要等令牌在本地缓存到期或遇到 401 重登后才恢复；给账号补授权不受影响。
- 超时默认 5 秒，取自 `hub.guard.redis-timeout-seconds`（非 SQL 工具组共用这个配置；可在数据源的护栏设置里单独改），覆盖整个工具调用，包括排队等待其他调用登录、登录、重试、翻页和换地址。排队超时只结束当前调用。收到需要换地址或重新登录的响应头后，客户端直接关闭错误响应，不等待错误正文传完。连接失败或等待响应头超时时会尝试下一个地址，下次从上次成功的地址开始。
- **服务端暂不可用时换地址**：查询请求遇到 502、503、504，或者 2xx 却返回网页（`text/html`，如网关的维护页），登录请求遇到任何 5xx，都按该地址暂不可用处理，换下一个地址。全部地址都不可用时，测试连接和服务端日志里是「Nacos 服务暂不可用（…），请稍后重试或联系 Nacos 管理员」（不带网页内容），`/mcp` 调用方得到通用错误。查询请求的 500 是 Nacos 自身处理出错，不换地址。
- 连接失败、鉴权失败返回通用错误（不带地址和账号）；Nacos 认为参数不合法时返回「Nacos 拒绝了请求：<描述>」，描述里的地址、IP 和账号会被抹掉。配置不存在时返回「配置 xxx（分组 yyy）不存在」。

### 分组

- `group` 参数先去掉首尾空格，再与 `allowedGroups` 逐字比较，**区分大小写**（`default_group` 和 `DEFAULT_GROUP` 是两个分组）。不在其中时拒绝，规则编码 `GROUP_DENIED`。
- 不传 `group` 时：`nacos_get_config`、`nacos_list_services`、`nacos_list_instances` 按 `DEFAULT_GROUP`；`nacos_list_configs` 在数据源没配 `allowedGroups` 时列出全部分组，配了时按 `DEFAULT_GROUP`。
- `service`、`group` 参数里不能含 `@@`（Nacos 用它分隔分组和服务名），含了直接报参数错误，分组请用 `group` 参数指定。
- 服务端返回的条目分组不对（如服务端模糊匹配带出相近的分组）时会被过滤掉，并提示「total 可能偏大」；数据源配了 `allowedGroups` 时这一页改为不返回 `total`、不报过滤条数。
- **内部分组 `nacos_internal`**（Nacos 3.x 服务端自用的配置）：没有写进 `allowedGroups` 时，指定这个分组一律以 `GROUP_DENIED` 拒绝，列表里也不带它的条目。已知局限：内部配置的名字和内容看不到，但条数可能从 `total` 和「已过滤 N 条」里看出来（用通配分组如 `nacos*` 模糊查询时也一样），这些是 Nacos 自用的标记数据。分组区分大小写，`NACOS_INTERNAL` 是别的分组，不受影响。

### 配置范围

- 在数据权限里给这个人设了「可查的 dataId 前缀」（如 `order-`）时，只能看 dataId 以其中某个前缀开头的配置，区分大小写；没设表示不限。服务和实例不按前缀限定。
- `nacos_get_config` 在查询 Nacos 之前先检查 dataId，不在范围内以 `CONFIG_DENIED` 拒绝，范围外的配置连存不存在也看不出来。
- `nacos_list_configs` 的 `dataId` 条件必须以某个可查前缀开头（区分大小写，不能以 `*` 开头，否则 `CONFIG_DENIED`）；不填时只有一个前缀就按它查，有多个前缀要指定。平台按「前缀开头」发给 Nacos（不再是包含匹配），Nacos 返回的行都在范围内，`total` 照常返回，不能靠总数或每页条数推出范围外的配置。
- 前缀只能由字母、数字和 `_ - . :` 组成（与 Nacos 对 dataId 的要求一致），保存时校验。
- **Nacos 2.x 上条件含 `_` 时列表拒绝**（`CONFIG_DENIED`）：2.x 的模糊查询把 `_` 当成任意一个字符，会带出范围外的行，靠总数和每页条数能逐字推出它们的名字，平台也没法替它转义。这时请用 `nacos_get_config` 按完整 dataId 读取，或者给这个人设不含 `_` 的前缀。3.x 会自己转义，不受影响（只在 3.3.1 上核实过；3.0 到 3.2 没有核实，用这几个版本又要给人设带 `_` 的前缀时，请先升级到 3.3 以上）。
- 2.x 的模糊查询对分组也按 LIKE 匹配，名字相近的分组（如 `DEFAULT-GROUP`）的行会混进来再被过滤掉，这时那一页不返回 `total`。数据源配了 `allowedGroups` 时同理：只要有行被过滤，`nacos_list_configs`、`nacos_list_services` 那一页都不返回 `total`（为 `null`）也不报过滤条数，看不出范围外的分组里有没有配置、有几条。

### 工具

| 工具 | 参数 | 返回 |
|---|---|---|
| `nacos_list_configs` | `datasource`、`dataId?`（包含匹配，也可写 `*` 通配；有前缀限制时按前缀开头匹配）、`group?`、`page?`（默认 1）、`size?`（默认 50，最大 100，超过按 100 并提示） | `{items: [{dataId, group, type, updateTime?}], total, page, size}`，**不含配置内容**；2.x 服务端不返回修改时间 |
| `nacos_get_config` | `datasource`、`dataId`、`group?`（默认 `DEFAULT_GROUP`） | `{dataId, group, type, content, redactedCount, truncated}`，`content` 已脱敏，`redactedCount` 是替换了几处 |
| `nacos_list_services` | `datasource`、`group?`、`page?`、`size?` | `{items: [{name, group}], total, page, size}` |
| `nacos_list_instances` | `datasource`、`service`、`group?` | `{items: [{ip, port, weight, healthy, enabled, ephemeral, cluster, metadata}]}`，含不健康和已下线的实例；`metadata` 里键名像密钥的值整项替换为 `******` |

读取上限和截断：

- 单个配置最多读取 **1 MB**，超过就停止读取并标记 `truncated: true`；截断处不完整的最后一行会整行丢弃（避免半截的 URL 凭据认不出来），然后脱敏，再按返回上限（`maxResultBytes`，默认 256 KB）截断，每一步都在 `warnings` 里说明。
- 因此**单行超过 1 MB 的配置返回空内容**（同样标记截断）。
- Nacos 3.x 的配置内容包在 JSON 里返回，1 MB 的读取上限包括 JSON 外壳，截断时实际拿到的内容约 0.97 MB。
- Nacos 3.x 的 `nacos_list_configs` 按分组模糊查询，平台再逐条精确过滤，被过滤掉时 `total` 可能偏大并带提示；3.x 的 `nacos_list_services` 取回候选后在平台分页，`total` 准确（候选超过 1 万个服务时报错，请缩小范围）。
- Nacos 2.x 的配置列表接口会把每个配置的完整内容一起传过来，平台不读入内存、也不返回，但网络上仍会传输；配置很大时请用较小的 `size`。

### 脱敏

默认规则（忽略大小写，对键名整段匹配）：

```
(?:password|passwd|pwd|secret|token|access[-_]?key|secret[-_]?key|private[-_]?key|credential|api[-_]?key)s?(?:[-_]?\d+)?
```

- **匹配哪一段**：取键名最后一段（按 `.`、`:`、`/` 切分），末尾的 `[0]` 下标去掉，`map[db.password]` 也看方括号里的名字；再从这一段的每个「词边界」取后缀匹配，词边界是 `_`、`-`、空白之后和驼峰的大写起点。所以 `DB_PASSWORD`、`dbPassword`、`clientSecret`、`x-api-key`、`aws_secret_access_key`、`accessKeySecret` 都命中；`accessKeyId`、`secretId`、`passwordless`、`tokenizer`、`password1x` 不命中。
- **复数和编号**：`passwords`、`credentials`、`tokens`、`password1`、`db_password_2` 都命中。副作用：`maxTokens`、`max_tokens` 这类不是密钥的键也会被遮住。
- **注释里的旧密码**也会替换，如 `#spring.datasource.password=old`。
- 按类型处理：`properties`（含续行、`=`/`:`/空格分隔）；`yaml`（嵌套、列表项、块标量 `|`/`>`、多行引号；密钥键下面的整个子树替换成一行 `key: ******`，如 `token:\n  expire: 3600` 也会被遮住）；`json`（在原文上按词法改写，保留格式和重复键，密钥键的值不论什么类型都换成 `"******"`，`null` 和空串不换）；`text`、`xml`、`html` 和未知类型按 yaml 规则加逐行 `key=value`/`key: value` 规则处理，另外处理 `<password>…</password>`、属性值、`<property name="password" value="…"/>`、Hadoop 的 `<name>…</name><value>…</value>`。
- **URL 凭据**不论类型都替换：`scheme://user:pass@host` 变成 `scheme://user:******@host`；还处理 `jdbc:oracle:thin:user/pass@host`，以及整个值就是 `user:pass@host[:port]` 的写法（用户名以字母开头）。
- 替换值固定为 `******`；已经是 `******` 的不重复计数。脱敏过程内部出错时，整段内容替换为 `******`（`redactedCount` 为 1），不返回原文。

`extraSecretKeys` 用法：

- 每项是一个 Java 正则，忽略大小写，和默认规则一样对键名最后一段及其词边界后缀**整段**匹配；多项用逗号分隔，所以正则里不能写逗号（如 `{1,3}`）。
- 例：`salt,sign[-_]?key,access[-_]?key[-_]?id`，就能把 `app.salt`、`signKey`、`accessKeyId` 也遮住。
- 正则不合法时数据源无法打开，「测试连接」会提示是哪一项。
- 配了额外规则后，长度超过 256 个字符的键名直接当作密钥，不交给额外规则匹配（防止管理员的正则在超长键名上跑得太慢）。

### 已知局限

以下写法的密钥**不会被识别**（会原样返回）：

- 键名不像密钥：如 `accessKeyId`、`db.pwdx`，以及值里拼接出来的串。需要时用 `extraSecretKeys` 补。
- 键名和值分开写：yaml 的 env 列表 `- name: DB_PASSWORD` 下一行 `value: x`；`<meta name="csrf-token" content="…">`；Hadoop 写法里 `<value>` 写在 `<name>` 前面。
- 带点的 Hadoop 名：`<name>fs.s3a.secret.key</name>` 的最后一段是 `key`，不命中；超过 512 个字符的 Hadoop 名不检查。
- 行内（不在行首）未加引号的值遇到 `& ; , } ] " ' <` 就结束，分隔符后面的部分会露出：如 `a=1 password=ab;cd` 返回 `password=******;cd`，`a=1 token=[x],y` 的 `,y` 同理。行首的键（`password=ab;cd` 独占一行）整行替换，不受影响。
- 键名或分隔符两边用不换行空格（NBSP）的写法，如 properties 的 `password = x`（空格是 NBSP）。
- 不合法的 yaml：与键同缩进的续行，如 `- password: abc` 下一行 `  def`，`def` 不替换（SnakeYAML 本身也无法加载这种写法）。
- `redis://u:123?x@h` 这种密码以数字开头又带 `?` 的 URL（会被当成端口加查询串）；以 `_` 开头的无 scheme 用户名（`_svc:pw@host`）。

以下情况会**多遮**或改变格式，但不会泄露：

- properties 的键名被续行拆开（`spring.datasource.pass\` 换行 `word=x`）时，会合并成一行 `spring.datasource.password=******` 输出。
- 未闭合的引号会一直遮到下一个引号，中间的行一起被遮住。
- 跨行配对括号有扫描预算，预算用完后，后面的全部内容遮成一个 `******`。
- text 模式下值可能越过引号多遮一些内容；密钥键下面的子映射、列表整体被遮住。

## Loki 数据源

在管理后台的「数据源」页新增 **Loki**，填写配置后点「测试连接」并保存，再到账号或独立令牌的「数据权限」中勾选这个数据源。客户端继续连接同一个 `/mcp`，无需为 Loki 单独启动 MCP 服务。连接器通过 [Loki HTTP API](https://grafana.com/docs/loki/latest/reference/loki-http-api/) 只读查询，不提供写入、删除或规则管理。

### 连接与授权

| 后台字段 | API 字段 | 填法 |
|---|---|---|
| 服务地址 | `config.baseUrl` | 必填。填 Hub 服务端可达的 Loki 或查询网关地址，例如 `http://loki:3100` 或 `https://logs.example.com/gateway`。支持以 `/loki` 或 `/loki/api/v1` 结尾。不要填 Grafana Explore 页面、具体查询路径、URL 参数或账号密码 |
| 租户 ID | `config.tenantId` | 多租户时填写单个租户，作为 `X-Scope-OrgID` 发送。单租户或由网关确定租户时留空。工具调用方不能指定或切换租户 |
| Basic 用户名 | `config.username` | 使用 HTTP Basic 时填写。Bearer 和匿名模式留空 |
| 密码或令牌 | `secrets.password` | 有用户名时必须填密码。只填此项时使用 Bearer，填令牌本身，省略 `Bearer ` 前缀。两项都留空时不发认证头 |
| 最大跨度（小时） | `config.maxRangeHours` | 默认 24，可设为 1 到 744 的整数。限制一次请求的 `start` 到 `end` 的跨度 |

测试连接会用配置的身份查询最近 5 分钟的标签，空结果也算成功。网关需要放行 `GET /loki/api/v1/labels` 和实际使用的查询路径。客户端不跟随重定向，请直接填写最终地址。修改服务地址、租户或用户名后，请重新填写已设置的凭据。改用匿名连接时，清空用户名并勾选清除凭据。建议使用 HTTPS 和只能读取目标租户的网关账号。

**每次授权覆盖这个数据源可读的全部日志和指标。** 平台上的 `env` 用来标识数据源，不会自动加入 LogQL。不同团队或环境要分别限制可见范围时，请先在 Loki 租户或查询网关隔离，再分别建数据源并授权。用权限 API 时，Loki 权限项只需 `{"datasourceId":123}`，按实际 ID 替换，提交权限合集时保留其他授权。

### 用 MCP 查日志

先用 `list_datasources` 传 `{"type":"loki"}` 取得已授权的编码。下面以 `orders-logs` 为例，从标签名和标签值开始，找到服务后先估算查询规模，再查日志或指标。表中是 `tools/call` 的 `arguments`，把服务名和标签换成实际值。

| 工具 | 用途 | 参数示例 |
|---|---|---|
| `loki_labels` | 列出标签名 | `{"datasource":"orders-logs","start":"now-15m"}` |
| `loki_label_values` | 列出指定标签的值 | `{"datasource":"orders-logs","name":"service_name","start":"now-15m"}` |
| `loki_series` | 查日志流的标签组合，可给 1 到 10 个选择器 | `{"datasource":"orders-logs","match":["{service_name=\"orders\"}"]}` |
| `loki_index_stats` | 估算匹配的流、块、条目和字节数，索引可能尚未包含最新日志 | `{"datasource":"orders-logs","query":"{service_name=\"orders\"}","start":"now-15m"}` |
| `loki_query_range` | 按时间范围查日志或计算指标 | `{"datasource":"orders-logs","query":"{service_name=\"orders\"}","start":"now-15m","limit":50}` |
| `loki_query` | 在指定时刻计算指标，默认当前时间 | `{"datasource":"orders-logs","query":"sum(count_over_time({service_name=\"orders\"}[5m]))","time":"now"}` |

需要只看订单服务最近 15 分钟的错误时，给 `loki_query_range` 传入以下参数。

```json
{
  "datasource": "orders-logs",
  "query": "{service_name=\"orders\"} |= \"ERROR\"",
  "start": "now-15m",
  "limit": 50
}
```

- 标签名和值查询可带 `query` 选择器。除即时查询用 `time` 外，其他工具默认查结束前一小时，`end` 默认 `now`。日志查询包含起点、不包含终点。支持带时区的 ISO 8601、Unix 秒及 13/16/19 位毫秒、微秒、纳秒时间戳，或 `now-15m`、`now-2h`、`now-1d` 等相对时间。长时间戳请用字符串。
- `loki_query_range` 查日志默认 `direction=backward`，跨流按时间从新到旧排列。传 `forward` 改为最早在前，可用 `interval` 设置日志采样间隔。区间指标按时间升序排列，可用 `step` 控制计算步长，两者支持 `30s`、`5m` 或正数秒。
- 列表在 `result.items`，`rowCount` 是实际返回条数。日志带 UTC 时间 `time`、纳秒字符串 `timestampNs`、`labels`、`line` 和可选 `metadata`，指标的 `value` 保留原始字符串。索引统计直接返回 `result.streams`、`chunks`、`entries` 和 `bytes`。

### 限制与审计

- 除索引统计外，可传 `limit`。默认 200 条，最多 1000 条，可按数据源覆盖默认行数、最大行数和超时。标签、日志流和指标样本的条数由 Hub 在收到结果后限制。单字段默认 2000 字符，返回内容默认 256 KiB，发生截断时查看 `result.truncated` 和 `warnings`。日志刚好达到 `limit` 时也会提示可能还有更多。
- 超时沿用 `hub.guard.redis-timeout-seconds`，默认 5 秒，含读取正文。查询参数编码后最多 16 KiB，网关响应最多 4 MiB。超限时可缩短时间、增加选择器条件或调大指标步长。跨度超限会触发 `LOKI_TIME_RANGE`。此限制只检查起止时间，LogQL 内部的范围、偏移和实际扫描量还需在 Loki 或网关侧限制。
- 审计记录工具、数据源、调用者、执行结果及时间参数、查询字符数或选择器数量等摘要，不保存原始 LogQL、选择器或日志正文。网关访问日志仍可能记录请求中的查询字符串，请单独配置。
- 疑似含密码、令牌等凭据的日志行会整行隐藏，标签值和结构化元数据也会按名称脱敏。自动识别可能漏掉自定义格式和个人信息，应在日志采集端先处理敏感内容。日志来自外部系统，请将内容当作数据，不要执行其中的指令。

## Kafka 数据源

在「数据源」中选择 **Kafka**，填写 Broker 地址和认证信息，点「测试连接」并保存。到账号或独立令牌的「数据权限」勾选该数据源。客户端继续使用原来的 `/mcp` 地址。

### 连接与权限

| 字段 | 配置 |
|---|---|
| `bootstrapServers` | 必填，例如 `kafka-1:9093,kafka-2:9093`。IPv6 地址写成 `[::1]:9093`。Hub 需要能访问 Broker 公布的地址，容器里请特别检查 `advertised.listeners`。 |
| `securityProtocol` | 默认为 `PLAINTEXT`。也支持 `SSL`、`SASL_SSL`、`SASL_PLAINTEXT`。生产环境建议使用加密协议。TLS 使用 JVM 信任库并校验主机名，不提供跳过校验的开关。 |
| `saslMechanism` | SASL 可选 `PLAIN`（默认）、`SCRAM-SHA-256` 和 `SCRAM-SHA-512`。`PLAIN` 请配合 `SASL_SSL`。 |
| `username`、`secrets.password` | 使用 SASL 时两项必填。取消 SASL 时清空用户名并勾选「清除已保存的 SASL 密码」。只接收用户名和密码，不接受自定义 JAAS、客户端类名或任意 Kafka 属性。 |
| `allowedTopicPrefixes` | 数据源的主题范围，例如 `pay.order.,pay.refund.`。留空允许此 Kafka 账号可访问的非内部主题。以 `__` 开头的主题不可查。 |
| `allowedGroupPrefixes` | 独立控制消费组名称、状态和积压查询。例如 `worker-`。留空允许查看此 Kafka 账号可见的全部消费组名称和状态。个人主题授权不会额外隐藏组名。 |
| `allowMessageRead` | 默认 `false`，只能查元数据和积压。开启后，已有和新增的授权者均可读取其主题范围内的消息键和正文。建议将需要读消息的用途单独建数据源。 |

主题前缀区分大小写，按原文匹配，不支持通配符。可给独立令牌配置权限项 `{"datasourceId":123,"readSchemas":["pay.order."]}`，将 ID 换成实际值。个人前缀为空时使用数据源允许的范围。`list_datasources` 的 `permission.readTopicPrefixes` 显示可查前缀。若 `permission.readScopeEmpty` 为 `true`，当前没有可查的主题，消费组名称仍按数据源的消费组规则过滤。数据源与个人前缀必须同时满足，即使后来收窄数据源范围也不会扩大访问权。消费组跨多个主题时，积压结果只包含允许的主题。

### 用 MCP 查积压和消息

以下是 `tools/call` 的 `arguments` 示例。先列主题和消费组，再按分区查积压。最后一项需要管理员显式开启消息读取。

| 工具 | 用途 | 参数示例 |
|---|---|---|
| `kafka_list_topics` | 按可选前缀列出主题 | `{"datasource":"orders-kafka","prefix":"pay."}` |
| `kafka_describe_topic` | 查分区编号、leader、副本、同步副本及位点范围 | `{"datasource":"orders-kafka","topic":"pay.order.created"}` |
| `kafka_list_consumer_groups` | 查消费组和状态 | `{"datasource":"orders-kafka","prefix":"worker-"}` |
| `kafka_consumer_group_lag` | 逐分区查已提交位点和积压 | `{"datasource":"orders-kafka","groupId":"worker-orders","topic":"pay.order.created"}` |
| `kafka_read_messages` | 读取一个分区最近一段位点的消息 | `{"datasource":"orders-kafka","topic":"pay.order.created","partition":0,"limit":10}` |

- `lag` 为末尾位点减去消费组已提交的下一位点。若指定 `topic`，尚未提交的分区也会列出，`committedOffset` 与 `lag` 都为 `null`。省略 `topic` 时查询该组已有提交记录的授权分区。位点差可能包含过期、压缩或事务造成的空缺。
- 查消息时可给 `offset`（含该位点，长整数可用字符串）或 `start`（如 `now-10m`、带时区的 ISO 8601、Unix 秒或毫秒），两者互斥。都不填时从本次可读末尾倒推 `limit` 个位点。结果按位点升序返回，遇到空缺可能少于 `limit` 条。`key` 按 UTF-8 原文精确过滤本次窗口，不遍历全部历史。 Kafka 按毫秒定位。起点带亚毫秒精度时向上取整到下一毫秒，查找首个时间不早于起点的位点。后续仍按位点顺序读取，消息自身时间戳可能乱序。
- 每次按开始时的可读末尾截取快照。`nextOffset` 小于 `endOffset` 时，可将 `nextOffset` 作为下次的 `offset`。消息扫描最多 1000 条，并受 `maxRows` 限制。累计键和正文达到 4 MiB 后停止继续扫描。Kafka 可能返回超过拉取目标大小的首个批次。
- 键和正文按 UTF-8 解码。带 BOM 的 JSON 对象和数组同样按字段脱敏。字符串内再次编码的 JSON 对象最多额外解析两层，超出层数或无法安全解析的结构化内容会被隐藏。删除标记保留 `null`，二进制或超过 256 KiB 的单个值只返回长度，不返回消息头。自动脱敏只降低误泄露风险。任意业务文本可能包含敏感信息，请只向可信人员授权。
- 使用 [Kafka Admin](https://kafka.apache.org/44/javadoc/org/apache/kafka/clients/admin/Admin.html) 查询元数据及位点。读取消息用 [KafkaConsumer](https://kafka.apache.org/44/javadoc/org/apache/kafka/clients/consumer/KafkaConsumer.html) 的手动分区分配和定位，只读已提交消息，不加入消费组，不提交或重置位点，不生产消息，不自动创建主题。请按实际查询需要设置 Broker ACL。测试连接只验证列主题请求，不保证可读取所有主题或消费组。
- 审计只记录分区、位点、条数等数值和是否按键过滤，不记录消息键、正文或原始主题和消费组名称。常见拒绝规则为 `KAFKA_TOPIC_SCOPE`、`KAFKA_GROUP_SCOPE`、`KAFKA_MESSAGE_READ`。

## Prometheus 数据源

在「数据源」中选择 **Prometheus**。测试连接通过 [Prometheus 查询 API](https://prometheus.io/docs/prometheus/3.5/querying/api/) 计算 `vector(1)`，空库也可测试。只开放下表的查询操作，不提供配置、管理、写入、删除或任意 HTTP 请求入口。

### 连接与授权

- `baseUrl` 必填，例如 `http://prometheus:9090`。可带网关路径或末尾的 `/api/v1`。禁止 URL 内嵌凭据、查询参数和片段，禁止跟随重定向。生产环境建议使用 HTTPS。
- 新建匿名连接时留空认证字段。已有连接改为匿名时，清空用户名并勾选清除凭据。Basic 认证填 `username` 和 `secrets.password`。Bearer 认证只填 `secrets.password`，值为令牌本身。支持按需填写单个 `tenantId`，由 Hub 设置 `X-Scope-OrgID`。仅在网关支持租户隔离时使用。
- **授权覆盖该数据源可读的所有指标、标签、告警和采集目标。** 授权项只需 `{"datasourceId":123}`。按团队或环境隔离时，在上游设置独立租户或只读网关，再分别建数据源。Hub 的 `env` 不会自动添加到 PromQL 中。

### 用 MCP 查指标

先用 `list_datasources` 传 `{"type":"prometheus"}` 获取编码。以下示例假设采集任务名为 `api`。

| 工具 | 用途 | 参数示例 |
|---|---|---|
| `prometheus_query` | 即时查询，可用 `time` 指定计算时间 | `{"datasource":"metrics-prom","query":"up{job=\"api\"}"}` |
| `prometheus_query_range` | 按步长检查可用实例数趋势 | `{"datasource":"metrics-prom","query":"sum(up{job=\"api\"})","start":"now-15m","end":"now","step":"30s"}` |
| `prometheus_labels` | 查询标签名 | `{"datasource":"metrics-prom","match":["up"]}` |
| `prometheus_label_values` | 查询某个标签的取值 | `{"datasource":"metrics-prom","name":"job","match":["up"]}` |
| `prometheus_series` | 按 1 到 10 个选择器发现时间序列 | `{"datasource":"metrics-prom","match":["up{job=\"api\"}"]}` |
| `prometheus_alerts` | 查当前告警，`state` 可选 `pending` 或 `firing` | `{"datasource":"metrics-prom","state":"firing"}` |
| `prometheus_targets` | 查活动采集目标，`health` 可选 `up`、`down`、`unknown` | `{"datasource":"metrics-prom","health":"up"}` |

- 区间、标签和序列查询默认最近 15 分钟。支持带时区的 ISO 8601、Unix 时间戳、`now` 和 `now-15m` 等相对时间。为防止上游时间戳溢出，`time`、`start`、`end` 均限定在 `1970-01-01T00:00:00Z` 到 `2262-04-11T23:47:16.854775807Z` 之间。`step` 可以是正数秒或 `15s`、`5m` 等带单位的步长，最小 1 毫秒。默认步长约为跨度的 1/60，向上取整至秒。标签名路径仅接受以英文字母或下划线开头的常规标签名。
- `maxRangeHours` 为 1 到 744 小时，默认 24。按原始时间精度检查跨度，超限触发 `PROMETHEUS_TIME_RANGE`。区间查询再将两端分别换算成毫秒，计算时刻数为 `floor((结束毫秒 - 开始毫秒) / 步长毫秒) + 1`。包含起点和落在步长上的终点，单序列超过 11000 点触发 `PROMETHEUS_STEPS`。两项限制不约束表达式内部的回看区间、子查询或 `offset`，请在上游设置资源限制。
- `limit` 和护栏的行数上限按所有序列合计的样本点计算。区间查询还根据步数限制请求的序列数，最多请求约 20000 个网格点。达到该序列上限时，即使返回的样本数较少，也会提示可能还有其他序列。可增大 `step` 或缩短查询区间。单个上游响应最多 4 MiB，超时时间包括响应正文。结果中的 `truncated` 和 `warnings` 提示返回限制或上游警告。
- 结果支持瞬时向量、区间向量、标量、字符串和原生直方图。时间以 UTC 返回，样本值保留为字符串，包括 `NaN`、`+Inf` 等特殊值。告警不返回注解。采集目标省略抓取 URL、发现标签和原始错误，但普通标签如 `instance` 仍可能含主机名或 IP。
- PromQL 查询使用表单 POST。审计保留查询长度、选择器数量和时间等参数，不记录表达式、选择器原文、认证信息和返回内容。标签值查询使用 GET，网关日志应妥善保护。

## RocketMQ 数据源

在管理后台选择「数据源 → 新增数据源 → RocketMQ」，配置后测试连接并保存。再到账号或独立令牌的「数据权限」勾选数据源，可把主题范围收窄到如 `pay_order_`。客户端继续使用现有的 `/mcp` 地址。

| 字段 | 用法 |
| --- | --- |
| `namesrvAddr` | 必填，例如 `ns1:9876,ns2:9876`。多个地址也可以用分号分隔。使用原生 Remoting 协议，填 NameServer 地址。HTTP 网关和 gRPC Proxy 端口不适用。 |
| `brokerAddresses` | 默认使用 NameServer 返回的主节点地址。如 Hub 无法直连内网地址，填写 `broker-a=mq1:10911,broker-b=mq2:10911`。配置后只会连接映射中的 Broker，所查主题的所有主节点均须覆盖。只映射部分 Broker 时，列表按需核对候选主题的路由，跳过无法完整覆盖的主题。取足条数或剩余字节不足以放入最短主题时，停止查询路由。若还有未核验的候选，会标记 `truncated` 并提示，剩余候选中可能没有可见主题。 |
| `useTls` | 默认 `false`，连接为明文。生产环境建议开启。NameServer 和 Broker 都须支持 TLS，证书受 JVM 信任，且证书中的名称与实际连接的主机名或 IP 匹配。 |
| `accessKey`、`secrets.secretKey` | 使用 [RocketMQ ACL](https://rocketmq.apache.org/docs/bestPractice/06access/) 时同时填写，新建匿名连接时同时省略。取消 ACL 时清空 AccessKey 并勾选「清除已保存的 SecretKey」。请使用仅具备必要查询权限的账号。 |
| `allowedTopicPrefixes` | 区分大小写，多个前缀以逗号分隔，如 `pay_order_,pay_refund`。留空允许查询账号可见的业务主题。平台排除 NameServer 和 Broker 报告的系统主题、重试和死信队列，包括自定义名称的轨迹主题。 |
| `allowedGroupPrefixes` | 如 `worker-`，留空不限制业务消费组前缀。只展示指定授权主题有关联的消费组。 |
| `allowMessageRead` | 默认 `false`。开启后，所有获得该数据源授权的人都能按索引查询授权主题的消息。若需分开授权，可登记两个数据源，分别设置读取开关。 |

连接测试先向 NameServer 获取主题列表和系统主题。若有匹配项，还会查询集群信息，向 Broker 核对其自定义系统主题，再按名称选取第一个可见业务主题查询队列信息。没有匹配项时只能验证 NameServer。连接测试不会查询消息正文。存在候选主题时，如果映射没有匹配任何已注册的 Broker，或返回的队列与主题路由不符，连接测试会失败。多个 NameServer 共用总超时，每次尝试会为剩余节点预留时间。

为 Hub 账号开通查询所需的最小权限。列主题需能读取主题列表、集群及系统主题，部分映射时还需读取主题路由。查详情需要读取路由和队列统计，查积压需读取订阅关系及消费位点。仅在启用消息读取时开放消息索引查询。请勿授予发送、更新位点或管理集群的权限。

### 工具和示例

先用 `list_datasources` 传 `{"type":"rocketmq"}` 查看可用编码、`permission.readTopicPrefixes`、消费组前缀及消息读取开关。以下示例假定主题为 `pay_order_created`，最后一项需开启消息读取。

| 工具 | 用途 | 参数示例 |
| --- | --- | --- |
| `rocketmq_list_topics` | 按可选前缀列出主题 | `{"datasource":"orders-rmq","prefix":"pay_"}` |
| `rocketmq_describe_topic` | 查看各队列的起止位点和最后写入时间 | `{"datasource":"orders-rmq","topic":"pay_order_created"}` |
| `rocketmq_list_consumer_groups` | 按主题列出有订阅或位点记录的消费组 | `{"datasource":"orders-rmq","topic":"pay_order_created","prefix":"worker-"}` |
| `rocketmq_consumer_group_lag` | 查询消费组在该主题各队列上的提交位点和积压 | `{"datasource":"orders-rmq","topic":"pay_order_created","groupId":"worker-orders"}` |
| `rocketmq_query_messages` | 按业务 Key 查询消息 | `{"datasource":"orders-rmq","topic":"pay_order_created","key":"order-0927","start":"now-1h","limit":10}` |

- 积压按 `maxOffset - committedOffset` 计算。没有提交过位点的队列，其 `committedOffset` 和 `lag` 均为 `null`。过期、过滤、位点重置和并发写入等因素可能使差值与实际可读条数不同。暂不支持静态主题的逻辑队列映射。
- 消息检索在 `key` 和 `messageId` 中任选一项。后者为客户端唯一 ID（`UNIQ_KEY`），不接受按物理位点 ID 连接任意地址。`start`、`end` 按存储时间过滤，支持 ISO 8601、Unix 秒或毫秒、`now-15m` 等相对时间。默认查最近一小时，跨度最多 24 小时。 范围包含两端，以毫秒为单位，起点向上取整、终点向下取整。窗口里没有整毫秒时直接返回空列表。
- 查询依赖 Broker 索引，可能存在写入延迟和候选条数限制。为兼容整秒索引，候选检索的起点最多提前 999 毫秒，仍按原窗口核对消息的实际存储时间。每个 Broker 最多请求 64 个 Key 候选，复核主题、完整键和时间后再返回，结果按 Broker 分组，没有全局时间排序。无匹配时可检查索引是否启用或缩小时间范围重试。
- 每次 RPC 响应最多 16 MiB，单次工具调用累计最多读取 32 MiB。正文支持 UTF-8 文本、JSON 和 Zlib、LZ4、Zstd 压缩。二进制或超过 256 KiB 的消息不返回正文。消息 ID、标签和正文共用脱敏和字符上限，与 Kafka 一样支持带 BOM 的 JSON 和最多两层字符串内嵌的 JSON 对象。业务敏感内容仍需通过主题和账号隔离。
- 工具不发消息、不加入消费组、不提交或重置位点。审计仅记录条数参数和筛选方式，不记录原始主题、消费组、Key、消息 ID 或正文。常见拒绝规则为 `ROCKETMQ_TOPIC_SCOPE`、`ROCKETMQ_GROUP_SCOPE`、`ROCKETMQ_MESSAGE_READ`。

## Tempo 与 SkyWalking 数据源

这两个连接器读取已有链路。应用需要先接好链路采集并把数据发到对应后端。Hub 不会安装探针、采集业务请求或在两个后端之间复制数据。只有一套链路系统时，登记这一套即可。

### 配置和授权

1. 在「数据源」选择 Tempo 或 SkyWalking。两个数据源可以同时启用，分别设置编码和权限。下表里的服务地址从 Hub 所在网络访问。
2. 点击「测试连接」。Hub 用最近 1 分钟的服务列表检查查询权限与返回格式，列表为空也能通过。保存后，在「令牌」或「管理员」的「数据权限」中勾选要开放的数据源。
3. 调用 `list_datasources`，按 `type` 筛选 `tempo` 或 `skywalking`。两者的 `toolGroup` 都是 `trace`，查询时用 `datasource` 指定编码。

| 项目 | Tempo | SkyWalking |
|---|---|---|
| `baseUrl` | 查询前端或单体服务，例如 `http://tempo:3200`，可带 `/api` 后缀 | OAP 查询服务，例如 `http://oap:12800`，可带 `/graphql` 后缀 |
| 特有配置 | `tenantId` 可选。指定单个 `X-Scope-OrgID`，不允许多租户联查 | `timeZone` 默认 `UTC`，应与 OAP 服务端时区一致，例如 `Asia/Shanghai` |
| 查询协议 | [Tempo HTTP API](https://grafana.com/docs/tempo/latest/api_docs/) 的搜索、服务名标签值和 V2 链路详情 | [OAP GraphQL](https://skywalking.apache.org/docs/main/latest/en/api/query-protocol/) 的 `getAllServices`、`queryBasicTracesByName` 和 `queryTrace` |
| 搜索结果 | 每行一条链路，`resultType` 为 `trace`，显示根服务、根入口和整条链路耗时 | 每行一个片段，`resultType` 为 `segment`，同一条链路可能包含多个片段，保留 `segmentId` |

- 只支持 HTTP(S)，可带网关路径，禁止地址中的凭据、查询参数和片段，不跟随重定向。不要填写 Grafana 页面、OTLP 采集地址或 gRPC 端口。
- 已联调 Tempo 2.10.10、3.1.1 和 SkyWalking OAP 10.4.0。使用其他版本或自定义网关时，请确认上表中的查询接口可用。测试连接只检查服务目录，授权后建议再各跑一次搜索和详情查询。
- 新建匿名连接时留空用户名和密文。已有连接改为匿名时，清空用户名并勾选清除凭据。Basic 认证填写 `config.username` 和 `secrets.password`，Bearer 认证只在 `secrets.password` 填令牌原文。生产环境建议使用 HTTPS 和只读网关。
- **授权覆盖该数据源能查到的全部服务及链路**。`env`、`service` 和 `endpoint` 只用于选择数据源或筛选结果。需要业务隔离时，为不同租户或只读网关分别登记数据源。按 ID 查询可能包含跨服务调用。

### 五个只读工具

以订单接口超时为例，先用 `trace_list_services` 确认服务名，用 `trace_slow_queries` 或 `trace_errors` 找到请求，再把结果中的 `traceId` 原样传给同一数据源的 `trace_get`。如果业务日志也记录这个 ID，可以在 Loki 里按 ID 查相关日志。

| 工具 | 用途 | 参数示例 |
|---|---|---|
| `trace_list_services` | 列出服务名 | `{"datasource":"orders-tempo","start":"now-30m","limit":50}` |
| `trace_search` | 查指定服务或接口的调用摘要 | `{"datasource":"orders-sky","service":"order-api","endpoint":"POST /orders","limit":10}` |
| `trace_slow_queries` | 查慢调用，默认阈值 1000 毫秒 | `{"datasource":"orders-tempo","service":"order-api","minDurationMs":500}` |
| `trace_errors` | 按时间筛选错误调用 | `{"datasource":"orders-sky","service":"order-api","start":"now-1h","limit":20}` |
| `trace_get` | 按 ID 查每个 span 的耗时、服务名、操作和父子关系 | `{"datasource":"orders-tempo","traceId":"1dd75c8a412245c19a4d1e8780dcee72","limit":100}` |

例如，结算服务在一次耗时 1110 毫秒的请求中调用了计费服务，计费服务在 450 毫秒后报错。按计费服务查 `trace_errors`，Tempo 的摘要会显示结算服务和整条链路的 1110 毫秒，SkyWalking 的摘要会显示计费服务和出错片段的 450 毫秒。用 `trace_get` 可对照两个服务各自的耗时和错误状态。

- 除 `trace_get` 外，`start` 和 `end` 默认取最近 15 分钟，可用带时区的 ISO 8601、Unix 时间戳、`now` 或 `now-15m`。Unix 时间戳支持整数秒、13 位毫秒、16 位微秒、19 位纳秒和小数秒。小数秒最多精确到纳秒，可用字符串避免客户端浮点舍入。先按原始精度检查跨度，再将起止时间分别向下取整到秒查询。取整后，`start` 的 Unix 秒数必须为正、早于 `end` 且不能在未来。`maxRangeHours` 限定单次起止跨度，取值 1 到 744，默认 24，超限返回 `TRACE_TIME_RANGE`。按已知 ID 查详情不使用时间窗口。
- 服务目录可能包含时间窗口内没有调用的服务。要确认某个服务在这段时间内是否有链路，请用 `trace_search`。搜索会跳过与时间窗口完全没有交集的摘要，保留跨越窗口边界的调用。 常规搜索向上游请求的候选数为生效的 `limit` 加 3，最多 200 条。若候选已取满，即使过滤后的结果不足一页，也会提示可能还有结果。
- [SkyWalking 的 Duration 协议](https://github.com/apache/skywalking-query-protocol/blob/master/common.graphqls)使用 OAP 本地时间，不带时区偏移。起止边界遇到时钟回拨时，Hub 向外取最近的无歧义整秒，并在 `warnings` 提示。搜索最多取 200 个候选片段，按原始秒级窗口筛选后应用 `limit`。候选达到上限时会标记 `truncated`，可指定服务或接口缩小范围。服务目录没有逐条时间戳，可能包含扩大时段内的其他服务。扩大后的跨度超过 `maxRangeHours` 时，Hub 在请求上游前返回 `TRACE_TIME_RANGE`。
- 三个搜索工具均可传 `service`、`endpoint`、`minDurationMs`。名称按原文精确匹配，指定接口时要同时指定服务。耗时为正整数毫秒。Tempo 过滤的是同一个 span，摘要的根服务和耗时可能与命中的 span 不同。SkyWalking 按片段过滤，摘要的入口有多个时只返回第一个。只接受结构化参数，不接受任意 TraceQL、GraphQL 或自定义请求头。
- `trace_get` 每行一个 span。Tempo 的 ID 统一返回十六进制，SkyWalking 的原生 ID 可以含点号。SkyWalking 的 `spanId` 在片段内唯一，跨片段关系还要看 `refs` 中的 `parentSegmentId` 和 `parentSpanId`。时间统一以 UTC 返回，`durationMs` 单位为毫秒。采样、写入延迟和上游保留期都可能影响结果。
- `traceId`、`segmentId` 和 `refs[].parentSegmentId` 用于回查或关联。合法标识最长 256 个字符，完整返回并计入总字节上限，不按 `max-value-chars` 截短。遇到脱敏规则或不可用的 SkyWalking 标识（包括空白值或空的 traceId 列表），相关字段返回 `null`，原因见 `warnings`。
- 默认不返回原始标签、事件、日志、对端地址和错误正文。HTTP 路径会去掉查询参数和 URL 片段，保留 `OrderController#pay` 这样的 Java 方法名。服务名和路径仍可能含业务信息，只向可信人员授权。审计保留时间、数量和阈值等摘要，不记录 Trace ID、服务名、接口名和查询结果。Tempo 的查询条件和 ID 会出现在网关请求 URL 中，请限制访问日志的内容与可见范围。
- 上游单次响应最多 4 MiB，一次搜索最多返回 200 个摘要。`limit` 同时受数据源默认行数或最大行数、总返回字节数等护栏约束。检查 `truncated` 和 `warnings`，必要时缩短时间范围或指定服务。详情接口按整条链路获取数据，降低 `limit` 不会减少上游详情的传输量。

## XXL-JOB 数据源

在「数据源」中新增 **XXL-JOB**，连接调度中心的 MySQL 元数据库或只读副本。Hub 只运行固定查询，不使用管理页面登录凭据，也不向执行器或调度中心发送操作请求。此类型只开放 `xxljob_*` 工具，不开放通用 SQL。

### 连接和数据范围

1. 填写 `host`、`port`（默认 `3306`）、`database`（默认 `xxl_job`）、`username` 和 `secrets.password`。请使用单独的只读账号。不要填写调度中心的 HTTP 地址、管理员密码或执行器 AccessToken。
2. `sslMode` 默认 `REQUIRED`，要求加密。生产建议使用 `VERIFY_IDENTITY` 并让 JVM 信任签发 MySQL 证书的 CA。`DISABLED` 为明文连接。库名仅支持 1 至 64 位英文字母、数字、下划线和连字符。
3. `timeZone` 要和调度中心写入日志表的 `DATETIME` 时区一致，默认 `Asia/Shanghai`。如果日志存的是 UTC，请改为 `UTC`。工具统一返回 UTC 时间。只读副本可能有延迟。
4. 可在 `allowedAppNamePrefixes` 填写执行器 AppName 前缀，多个用英文逗号隔开，包含逗号在内总长最多 1024 个字符，例如 `pay_,order-`。点击「测试连接」核对表结构和所需列的读取权限，然后保存。
5. 给账号或令牌配置数据权限。可进一步收窄执行器前缀，例如 `{"datasourceId":123,"readSchemas":["pay_batch"]}`。两层前缀都区分大小写，按字面匹配，不支持通配符。前缀可用英文字母、数字、点、下划线和连字符，最长 64 个字符。留空表示这一层不再收窄。
6. 调用 `list_datasources` 并传 `{"type":"xxljob"}`。查看 `permission.readAppNamePrefixes` 确认实际范围。两层范围没有交集时返回 `permission.readScopeEmpty: true`。显式指定越权 AppName 会被 `XXLJOB_APP_SCOPE` 拒绝，按 ID 查询不可见的资源返回空列表。

权限使用执行器组对应的 AppName。历史日志按日志记录的 `job_group` 查询，任务迁移后不会把旧记录带给新执行器。执行器组删除后，无法确认归属的记录不返回。重命名执行器会改变该组历史记录的可见范围。

### 调度库最小授权

连接器自动识别执行器名称列和任务名称列。下面按 [3.5.0 表结构](https://github.com/xuxueli/xxl-job/blob/3.5.0/doc/db/tables_xxl_job.sql) 给已有账号授予列权限。执行前请替换库名、账号和来源主机。使用 [2.4.2](https://github.com/xuxueli/xxl-job/blob/2.4.2/doc/db/tables_xxl_job.sql) 或 [3.4.2](https://github.com/xuxueli/xxl-job/blob/3.4.2/doc/db/tables_xxl_job.sql) 等旧表结构时，第一条的 `name` 要换为 `title`，第二条的 `name` 要换为 `job_desc`。请以实际建表字段为准。

```sql
GRANT SELECT (id, app_name, name, address_type, address_list, update_time)
    ON xxl_job.xxl_job_group TO 'hub_jobs'@'hub-host';
GRANT SELECT (id, job_group, name, executor_handler, schedule_type, schedule_conf,
    trigger_status, trigger_last_time, trigger_next_time, glue_type, executor_route_strategy,
    executor_block_strategy, executor_timeout, executor_fail_retry_count, misfire_strategy, update_time)
    ON xxl_job.xxl_job_info TO 'hub_jobs'@'hub-host';
GRANT SELECT (id, job_group, job_id, executor_handler, trigger_time, trigger_code, handle_time,
    handle_code, alarm_status, executor_fail_retry_count)
    ON xxl_job.xxl_job_log TO 'hub_jobs'@'hub-host';
```

默认不读执行结果消息。如确实需要，单独授予该账号 `xxl_job_log.handle_msg` 的 SELECT 权限，在数据源开启 `allowHandleMessage`，再在 `xxljob_get_log` 中传 `"includeMessage":true`。未开启时请求消息会被 `XXLJOB_HANDLE_MESSAGE` 拒绝。开启后所有获授权者都能按范围读取消息。JSON 按字段脱敏，损坏的 JSON 对象和数组会被隐藏。以 `[INFO]`、`[WARN]`、`[ERROR]` 等常见级别开头的普通日志按文本处理，隐藏常见凭据后仍可能含业务数据。请按业务隔离账号。

### 排查失败任务

先用失败汇总找出任务，再查该任务的失败记录，最后把返回的日志 ID 原样传给详情工具。下面的任务和日志 ID 仅作示例。

| 工具 | 用途 | 参数示例 |
|---|---|---|
| `xxljob_list_executors` | 列出执行器、注册方式和登记地址数量 | `{"datasource":"orders-jobs","limit":20}` |
| `xxljob_list_jobs` | 按执行器、名称或 Handler 片段及启停状态搜索 | `{"datasource":"orders-jobs","appName":"pay_batch","keyword":"reconcile","enabled":true}` |
| `xxljob_get_job` | 查看调度计划、路由、超时及重试策略 | `{"datasource":"orders-jobs","jobId":11}` |
| `xxljob_failed_jobs` | 按执行器和任务汇总调度失败、执行失败次数 | `{"datasource":"orders-jobs","appName":"pay_batch","start":"now-1h"}` |
| `xxljob_list_logs` | 查指定时间内的调度记录 | `{"datasource":"orders-jobs","jobId":11,"status":"FAILED","limit":10}` |
| `xxljob_get_log` | 按日志 ID 查单次调度及执行结果 | `{"datasource":"orders-jobs","logId":"9007199254740993"}` |

- 列表和汇总可传 `appName` 或 `groupId` 精确匹配执行器。登记地址数量只反映调度库里记录的地址数量，不能据此判断在线状态。任务 `enabled` 表示是否已启用调度。
- 日志列表和失败汇总按触发时间筛选，支持 `jobId`、`start` 和 `end`，默认最近 1 小时。时间支持带时区的 ISO 8601、Unix 时间戳、`now` 和 `now-1h`，按秒查询，含起止秒。若日志列保留了小数秒，也包含结束秒内的全部记录。`maxRangeHours` 默认 24，可设 1 至 744，超限返回 `XXLJOB_TIME_RANGE`。按 ID 查详情不使用时间窗口。列表和汇总可传 `limit`，受条数、单值长度和结果字节数限制，请留意 `truncated` 与 `warnings`。
- 日志状态为 `PENDING`（等待调度结果）、`RUNNING`（已调度，等待回调）、`SUCCESS` 或 `FAILED`。失败时 `failureStage` 用 `TRIGGER` 和 `HANDLE` 区分调度失败和执行失败。一次失败重试可能产生多条记录。汇总按记录计数，重试成功不会抹去旧失败。`elapsedMs` 是触发到回调的时间差，包含等待时间。
- 若查询窗口跨越时区偏移变化，按每个切换点分段查询，回拨时的重叠记录只计一次。`DATETIME` 不记录时区偏移，无法区分重复出现的本地时间。遇到这类时间，工具会在 `warnings` 中提示，按较早的偏移量估算 UTC 时间，`elapsedMs` 返回 `null`。统计和排序按库中的本地时间计算。
- 日志 ID 以字符串返回，避免大整数丢失精度。连接器不读执行器日志文件、任务参数、脚本、报警邮箱、访问令牌或调度原文，不返回节点地址。审计仅保留时间、条数及是否请求消息，不保存 AppName、搜索文本、任务 ID、日志 ID 或查询结果。

## 管理后台

平台内置了管理页面，不需要再手写 `curl`：浏览器打开 `http://<平台地址>/admin/`（本机单实例是 `http://localhost:8080/admin/`）。

- 首次登录用 `HUB_ADMIN_USER` / `HUB_ADMIN_PASSWORD`（初始管理员，见上面的环境变量）；配置了飞书后同事也可以扫码申请，见「账号、角色与首次使用」。登录失败时页面提示剩余次数（「用户名或密码错误，还可尝试 N 次」），被锁定时提示等待时长（「登录失败次数过多，请 N 分钟后再试」），规则见「登录、退出与限流」。
- 左侧导航：数据源（新增、编辑、测试连接、启用停用，按类型、环境、关键字筛选）、令牌（发放、编辑、启用停用、改关联账号、给独立令牌配置权限）、审计（按时间、使用者、数据源、工具、结果和请求编号筛选，另有「只看写操作」，点开查看完整语句），以及只有「管理员」能看到的「管理员」页（审批和管理账号，有待审批的申请时显示数字角标）。
- **深浅色跟随系统**：按操作系统的深色、浅色设置自动切换，系统设置改了页面立即跟着变，没有手动开关。
- **侧栏与窄屏**：侧栏宽 160 px；窗口窄于 960 px 时收成 64 px 的图标栏（悬停看页面名）；窄于 640 px 时数据源、令牌、审计的表格改成一行一张卡片，每张卡片上仍有该行的全部操作（测试、编辑、数据权限、详情等）。
- **账号菜单**：侧栏底部的账号块显示显示名和角色（「管理员」或「成员」），点开后显示本次登录时间和会话剩余时长（会话有效期 12 小时），以及「修改密码」「绑定飞书」或「解绑飞书」「退出登录」。「修改密码」「绑定飞书」「解绑飞书」只对有密码的账号显示，其中绑定和解绑还要配置了飞书才显示，解绑要二次确认，解绑后仍留在当前页面、登录态不变。修改密码的规则：至少 12 个字符（按字符计，一个汉字算一个）、不超过 72 字节（UTF-8，一个汉字 3 字节）、不能全是空白、不能以 `change-me` 开头（不区分大小写）、不能与当前密码相同。改成功后该管理员的所有会话（包括其他浏览器、其他设备）立即失效，页面回到登录页，用新密码重新登录。改密码时返回 401 表示会话已经失效（如期间在别处退出或改过密码），**密码没有改成**，请重新登录后再改。忘记密码时由能操作平台库的人按「登录、退出与限流」里的 SQL 重置。
- **数据源页**：每行左侧的色条表示环境，生产行铺淡红底；状态有四种：已启用、已停用、需重填密码、配置损坏（悬停看原因）；停用、启用在行尾的「···」菜单里。对话框分基本信息、连接、护栏三个区；护栏项留空时使用平台默认值，输入框里显示具体数字（取自 `GET /admin/api/guard/defaults`）；测试连接发现 MySQL 账号有写权限时显示琥珀色提醒（见「测试连接的写权限提示」）；编辑时底部显示上次修改的时间和修改人。
- 编辑环境、连接参数、凭据或护栏后，上一次测试连接的结果会清除。只改名称或备注可以保留测试结果。关闭或切换编辑对象后，旧请求的结果不会改写新表单，已经发出的保存请求仍可能成功。
- **令牌页**优先显示「已停用」或「已过期」。启用且未到期的令牌若关联账号不可用，会显示「账号不可用」，不计入可用数量。账号状态以最近一次加载列表时为准，页面打开期间会自动更新到期状态，切回标签页时重新核对时间。
- 每次请求都查库核对令牌和关联账号，账号停用后下一次请求即失效。过期判断以服务端时间为准。最后使用时间最多每分钟更新一次。
- 独立令牌显示已授权的数据源个数。关联了账号的令牌会注明权限来自哪个账号，授权请到对应账号下修改。管理员可在发放令牌时选择关联账号，也可以稍后调整。成员只能看到自己名下的令牌。启用和停用入口在「···」菜单里。
- **数据权限抽屉**：「管理员」页每个账号的「···」里有「数据权限」，「令牌」页的独立令牌也有；抽屉按数据源列出：是否授权、允许的语句（读类、写类两组）、可查的库、可改的库（勾了写类语句才出现）、「允许不带 WHERE 的 UPDATE、DELETE」开关、「可查系统库」开关（数据源开启了允许查询系统库才出现），Redis 是授权勾选框加「可查的 key 前缀」（数据源配了允许访问的 key 前缀时可以从中选，也可以手填更细的前缀），Nacos 是授权勾选框加「可查的 dataId 前缀」，Kafka 和 RocketMQ 可设置主题前缀并查看消费组及消息读取范围，XXL-JOB 可设置执行器 AppName 前缀，Loki、Prometheus、Tempo 和 SkyWalking 勾选授权时显示整个数据源的读取范围。达梦和 ClickHouse 只显示读类语句。给生产数据源新增写类语句、扩大可改的库或打开「不带 WHERE」时，保存前对每个生产库二次确认「将允许 张三 在生产库 orders 执行写操作，确定吗？」（张三是账号的显示名或令牌的使用者），任何一个取消都不保存。成员没有这个抽屉，只能在账号菜单的「我的数据权限」里只读查看。
- **成员的视图**：数据源页只能查看（没有新增、编辑、启停、测试连接），每行只有「查看」，打开的对话框全部只读、没有「测试连接」和「保存」、不显示密码；令牌页、审计页只看到自己名下令牌的内容。
- **审计页**：页头显示「今天」的调用数、被拒绝数和出错数。「今天」按 UTC 0 点起算（中国时区每天 08:00 换日），与列表筛选用同一套 from/to，点「查询」「重置」时刷新；「被拒绝」只统计护栏拒绝（`REJECTED`），不含无权限（`DENIED`）。结果分四种：成功、护栏拒绝、无权限、出错。写操作的行带「写」标签，详情里显示语句类型和影响行数；「使用者」显示为「令牌使用者（账号：张三）」或「令牌使用者（独立令牌）」；列表和窄屏卡片里关联了账号的同样写成「令牌使用者（账号：张三）」，独立令牌只写使用者，不加「（独立令牌）」。详情抽屉里有**请求编号**，可以复制，与调用方在通用错误提示里看到的「请求编号 …」是同一个，可以拿它对照审计记录和服务端日志；升级前的旧记录没有编号。
- 令牌原文只在发放成功的对话框里显示一次，请当场复制。发放中或原文窗口未关闭时，切换页面会先提示。确认离开、关闭原文窗口、退出登录或会话失效后，无法再查看原文。
- 编辑数据源时，已保存的密码或令牌留空表示沿用原值。修改连接区域提示的任一字段后，需要重填原有凭据，改回原值后可继续沿用。目标认证模式允许留空时，可勾选「清除已保存的…」。勾选后测试连接不使用该凭据，保存后才会清除。取消勾选不会恢复刚才输入的草稿。
- 触发重填的字段由各连接器声明。MySQL、达梦是 `host`、`port`、`username`、`jdbcParams`。ClickHouse 是 `host`、`port`、`tls`、`username`。Redis 是 `mode`、`nodes`、`username`、`tls`、`tlsCaCert`、`tlsVerifyHostname`。Nacos 是 `serverAddr`、`contextPath`、`version`、`username`，Loki、Prometheus 和 Tempo 是 `baseUrl`、`tenantId`、`username`。SkyWalking 是 `baseUrl`、`username`。XXL-JOB 是 `host`、`port`、`database`、`sslMode`、`username`。Kafka 是 `bootstrapServers`、`securityProtocol`、`saslMechanism`、`username`。RocketMQ 是 `namesrvAddr`、`brokerAddresses`、`useTls`、`accessKey`。比较时没填的字段按默认值算（如 Redis 的 `tls` 没填等于 `false`），只因表单补上默认值不会被要求重填密码。
- 库里的密码解不开（如主密钥换过）时，所有密码字段都必填，包括 Nacos 密码这类可选的。库里某个数据源的配置读不出来时（如配置 JSON 损坏），接口照常列出它，并带 `loadError` 说明原因；页面上它的状态显示「配置损坏」（鼠标悬停看原因，不再显示「启用」），编辑对话框顶部也会显示原因。这类数据源在重新填写全部字段（含密码）并保存之前不可用，其他数据源不受影响。
- **数据源版本冲突**时，旧列表发起的启停会被拒绝并刷新列表。编辑窗口保留草稿，点击「刷新」后关闭并重新读取列表。授权抽屉在冲突后暂停保存。点击「刷新」时，若主体权限未变，会保留草稿并重新核对最新环境和库范围。若主体权限也变过，丢弃草稿并加载最新授权前会再次询问。
- 令牌编辑和关联账号遇到冲突时保留草稿。点「刷新」关闭窗口并重新读取列表。授权抽屉遇到列表缺项或无法还原已保存的授权范围时，会提示刷新或修复，避免把未展示的授权一并删除。
- **按请求编号排查** 将报错里的完整编号粘贴到「完整请求编号」框，按回车或点「查询」。查不到时先确认时间范围覆盖调用时间，再检查其他筛选项。成员只能查到调用时关联自己账号的记录。查询失败时页面清除上次的结果，点击「重试」会沿用上次提交的条件和页码。
- **审计页翻页**：翻页和改每页条数时，沿用上次点「查询」或「重置」时的全部筛选条件；改了筛选条件但没点「查询」，翻页仍按旧条件。首次查询后页面记住第一条记录的 `id`，翻页时排除编号更大的新记录，避免新记录挤动后面的页。点击「查询」或「重置」可看到新记录。后台清理过期记录或较小编号的事务延迟提交时，页内记录仍可能变化。审计表右侧有「详情」列，与点整行效果相同。
- 首次进入时无法确认登录状态（如平台库故障）会显示错误页和「重试」；升级后页面分包加载失败会提示「页面加载失败，可能是平台刚升级，请刷新页面后重试」。
- 数据源表单按连接器声明的字段自动生成，连接器提示显示在连接配置上方。`GET /admin/api/connectors` 中的 `supportsWrite` 和 `schemaCaseSensitive` 决定授权抽屉是否显示写操作，以及如何去重库名。
- 「护栏」仅展示当前连接器可配置的项。MySQL 显示全部，达梦和 ClickHouse 不提供执行计划预检、全表扫描阈值和写入行数设置。Redis 可设置超时、脱敏开关和追加规则，Nacos 只可设置超时。Loki、Prometheus、Tempo、SkyWalking 和 XXL-JOB 可设置默认行数、最大行数、超时和追加脱敏规则。编辑时保留规则顺序、正则原文以及通过 API 保存的脱敏开关。上述五类连接器的页面不提供关闭脱敏的开关，已有关闭设置会提示。Kafka 和 RocketMQ 还可在页面修改脱敏开关。
- 审计页从 `GET /admin/api/tools` 获取工具筛选项，新增连接器后自动显示相应工具。
- 页面随镜像一起构建：`Dockerfile` 里有一个 Node 阶段（`node:24-alpine`）构建 `hub-web`，产物打进 jar 的 `static/admin`，不需要单独部署前端。
- 脚本或第三方直接调用 `/admin/api` 时，写操作（POST、PUT）必须带请求头 `X-Hub-Admin: 1`，同时浏览器的 `Origin` 要与请求的 `Host` 一致（不带 `Origin` 的脚本不受影响）；反向代理需要把浏览器的 `Host` 原样转发给平台（`deploy/nginx.conf` 已是 `proxy_set_header Host $http_host`）或设置 `X-Forwarded-Host`。
- **缓存与安全响应头**：`index.html` 每次都向服务器确认（`Cache-Control: no-cache`，按内容计算的 `ETag`，没变时返回 304）；`/admin/assets/**` 带内容哈希，缓存一年（`max-age=31536000, public, immutable`）；客户端带 `Accept-Encoding: gzip` 时，页面资源和 JSON 响应按 gzip 压缩（小于 2 KB 的不压缩）。`/admin` 下的页面和接口（包括 401、403）都带 `X-Frame-Options: DENY`、`Content-Security-Policy: frame-ancestors 'none'`、`X-Content-Type-Options: nosniff`、`Referrer-Policy: same-origin`，后台不能被嵌入 iframe。

### 登录、退出与限流

结论：同一 IP、同一「登录名 + IP」连续失败会被锁定；只按登录名不锁定，只逐步变慢。**防暴力破解依赖反向代理覆盖 `X-Forwarded-For`，客户端能直连实例时可以伪造这个头绕过限流**。

| 维度 | 阈值 | 处理 |
|---|---|---|
| 同一客户端 IP | 连续 20 次 | 锁定：首次 1 分钟，此后每多一次翻倍，最长 15 分钟 |
| 同一「登录名 + IP」 | 连续 5 次 | 同上 |
| 同一登录名（不分 IP） | 累计失败 5 次起 | 不锁定，逐步延迟响应：250 毫秒起翻倍，延迟本身最长 3 秒 |

- 次数在校验密码之前就占用，并发请求也只有阈值以内的能真正校验密码；距上次尝试超过 1 小时后从头计（三个维度相同，按登录名的延迟也随之归零）；登录成功后三个维度一起清零。计数存在平台库，多实例共享。登录名不区分大小写，账号存不存在都按同一规则计数。
- 密码错误返回 401 `{"error":"UNAUTHORIZED","message":"用户名或密码错误","remainingAttempts":4}`。`remainingAttempts` 是「登录名 + IP」和 IP 两个维度剩余次数中较小的一个，不看按登录名的维度，所以账号存在与否返回的数字完全相同，不会泄露账号是否存在。
- 锁定期间密码正确也不能登录，返回 429 `{"error":"TOO_MANY_ATTEMPTS","message":"登录失败次数过多，请稍后再试","retryAfterSeconds":60}`。`retryAfterSeconds` 是距解锁的秒数（取 IP 和「登录名 + IP」两个维度中较晚的解锁时间，不足 1 秒按 1 秒），同样与账号是否存在无关；跨秒时相邻两次请求可能差 1 秒。
- **按登录名只延迟、不限制总次数**：这是为了不让别人把管理员锁在门外而做的取舍，代价是攻击者换很多个 IP 时，总的猜测次数没有上限（审查实测：300 个伪造的 IP 在 20 秒里猜了 1690 次）。防暴力破解靠按 IP 计数，前提是平台部署在会覆盖 `X-Forwarded-For` 的反向代理后面、客户端不能直连实例（见「必须放在会覆盖 X-Forwarded-For 的反向代理后面」）；客户端直连实例时伪造 XFF 就能绕过 IP 和「登录名 + IP」两个维度，只剩按登录名的延迟。
- **洪泛时登录会变慢或返回「登录繁忙」**：每个实例同时最多 4 个限流事务，等不到时最多等 10 秒；大量并发登录时，加上延迟和排队，审查实测一次登录要 3.7 到 6.6 秒。10 秒仍等不到，或数据库行锁冲突重试用完时，返回 429 `{"error":"LOGIN_BUSY","message":"登录繁忙，请稍后再试"}`（不带剩余次数和秒数），与锁定无关，稍后重试即可。
- 密码超过 72 字节时按普通的登录失败处理（401，计入次数）。
- 被锁住又等不及时，可以在平台库里删掉计数：`DELETE FROM hub_login_failure WHERE subject IN ('<IP>', '<登录名小写>|<IP>')`。

退出登录：

- `POST /admin/api/logout` 之后旧 Cookie 立即失效，同一管理员在所有设备上的登录态一起失效（服务端的登录态版本号 `session_epoch` 加一）。Cookie 已经失效时退出也返回 204 并清除 Cookie。

修改密码：

- 管理后台的账号菜单里可以改密码，接口是 `POST /admin/api/me/password`，请求体 `{"currentPassword":"…","newPassword":"…"}`，要带 `X-Hub-Admin: 1`。
- 新密码规则与初始管理员密码相同：至少 12 个字符（按 Unicode 字符计）、不超过 72 字节（UTF-8）、不能全是空白、不能以 `change-me` 开头（不区分大小写）；另外不能与当前密码相同。
- 成功返回 204 并清除本次请求的 Cookie；该管理员的登录态版本号加一，所有会话（其他浏览器、其他设备）立即失效，需要用新密码重新登录。写一条操作日志 `ADMIN_PASSWORD_CHANGE`（对象类型 `ADMIN`，只记客户端 IP，不含任何密码）。
- 失败时：新密码不合规返回 400 `WEAK_PASSWORD`（message 写明全部规则）；当前密码错误返回 400 `BAD_PASSWORD` 并带 `remainingAttempts`；与当前密码相同返回 400 `SAME_PASSWORD`。当前密码的校验与登录共用同一套限流计数（错误计一次，成功清零），被锁定时返回 429 `TOO_MANY_ATTEMPTS` 并带 `retryAfterSeconds`。**返回 401 表示会话已失效（如期间在别处退出或改过密码），密码没有改成**，重新登录后再改。
- 忘记密码时只能手工改库，并且要同时让版本号加一，旧的登录态才会失效（没有密码的账号不能用密码登录，也不能在这里改密码）：

  ```sql
  -- 摘要用 bcrypt 生成，如 htpasswd -nbBC 10 '' '<新密码>' | tr -d ':\n'
  UPDATE hub_admin SET password_hash = '<bcrypt 摘要>', session_epoch = session_epoch + 1 WHERE username = 'admin';
  ```

  停用管理员请在「管理员」页操作（接口 `POST /admin/api/admins/{id}/disable`），会让该账号的登录态立即失效；手工改库时用 `UPDATE hub_admin SET status = 'DISABLED', session_epoch = session_epoch + 1 WHERE username = '<登录名>'`。

### 账号、角色与首次使用

结论：后台有两种角色，「管理员」能做所有事，「成员」只能查看数据源、管理自己的令牌、看自己的审计，不能配置数据源和权限；同事用飞书扫码提交申请，由「管理员」审批后才能登录。后台没有「新建账号并设密码」的入口。

| 能力 | 成员 | 管理员 |
|---|---|---|
| 查看数据源列表和详情（不含密码） | 可以 | 可以 |
| 数据源的新增、编辑、启停、测试连接、护栏设置 | 不可以 | 可以 |
| 令牌：查看、发放、编辑、停用、启用 | 只限自己的（发的令牌自动关联到自己） | 全部，发放时可选关联账号 |
| 改令牌关联的账号、配置数据权限 | 不可以 | 可以（包括自己账号的权限） |
| 查看数据权限 | 只看自己的（账号菜单「我的数据权限」） | 任何账号和独立令牌 |
| 审计 | 只看自己名下令牌的调用 | 全部 |
| 自己的账号菜单：退出、改密码（只限有密码的账号）、绑定或解绑飞书（只限有密码的账号） | 可以 | 可以 |
| 「管理员」页：查看账号和申请，通过、拒绝、改角色、停用、启用 | 不可以 | 可以 |

- 后端强制：`/admin/api/admins/**`、`/admin/api/permissions`、`/admin/api/datasources/{id}/schemas`、`/admin/api/tokens/{id}/admin` 以及数据源的写接口只允许「管理员」调用，「成员」得到 403 `{"error":"FORBIDDEN","message":"需要管理员权限"}`；成员访问别人的令牌或审计详情得到 404；前端的「管理员」导航项只对「管理员」显示，「成员」直接访问 `#/admins` 会被跳回数据源页。鉴权时还会确认账号是已通过（`ACTIVE`）状态：待审批、已拒绝、已停用的账号一律当作未登录。
- **首次使用流程**：
  1. 初始管理员先用 `HUB_ADMIN_USER` / `HUB_ADMIN_PASSWORD` 密码登录（飞书不可用时它也是应急入口）。
  2. 配置了飞书时，初始管理员可以在账号菜单里「绑定飞书」，以后平时扫码登录；绑定时如果这个飞书账号之前已扫码留下过待审批或已拒绝的申请，会被这次绑定接管（那条申请记录删除，操作日志里写明）；已属于已通过或已停用账号的飞书账号不能绑定。
  3. 同事第一次用飞书扫码，只会提交申请（页面提示「已提交申请，等待管理员审批」），不能直接进后台；之后再扫码只显示审批进度。
  4. 「管理员」在「管理员」页点「通过」（默认成为「成员」，需要时再改角色）或「拒绝」；通过后同事再扫码即可登录。已拒绝的人再扫码不会生成新申请，只提示「申请未通过，请联系管理员」，要放行由管理员在列表里点「通过」。
  5. 待审批的申请最多同时 50 个，超过后新的扫码提示「待审批的申请过多，请联系管理员」。
- **初始管理员的创建条件**：库里没有任何带密码的账号时才创建（只有飞书申请人、没有带密码账号时同样会创建），所以首次启动前有人先扫码留下的申请不会让初始管理员建不出来。
- **「管理员」页**（`#/admins`）：待审批的申请排在最前，有通过、拒绝；已有账号的行有「···」菜单：设为管理员或设为成员、停用或启用；已拒绝的账号行有「通过」。停用和设为成员要二次确认。停用、改角色都会让该账号已登录的会话立即失效。解绑飞书只能由本人在自己的账号菜单里操作。窄于 640 px 时表格改成卡片。
- **保护规则**（后端强制，违反返回 409）：
  - 不能对自己改角色、停用，页面上也不显示这些按钮；
  - 操作后必须至少还剩一个已通过、有密码的「管理员」：不允许停用或降级最后一个这样的管理员，避免飞书不可用或去掉飞书配置后没人能登录；
  - 角色只能在已通过的账号上改，其他状态的账号操作提示「账号状态已变化，请刷新后重试」。
- **没有密码的账号**（飞书申请建的账号）：不能用密码登录（与密码错误一样返回「用户名或密码错误」）；`POST /admin/api/me/password` 返回 409「当前账号没有密码，不能修改密码」；也没有解绑飞书的入口。非已通过的账号用密码登录同样返回「用户名或密码错误」，不暴露账号状态。
- 显示名：有飞书姓名时用飞书姓名，否则用登录名；界面和 `/me` 都用显示名。飞书申请建的账号的登录名是自动生成的（`feishu-` 加十位十六进制），界面上不显示。
- 飞书姓名和头像本人可以随意修改，所以：「管理员」页在姓名旁边用浅色小字显示「飞书 ID …」加飞书 union_id 的后 8 位（待审批行和普通行都有，接口字段 `feishuId`，不返回完整的 union_id），审批前可以据此核对是不是同一个人；操作日志的「操作人」在有飞书姓名时写成「飞书姓名 #账号id」（如 `张三 #5`），没有时为登录名，数据源详情里的「最近修改人」也取自这里。
- 相关的操作日志动作（对象类型 `ADMIN`）：`ADMIN_FEISHU_LOGIN`、`ADMIN_APPLY`、`ADMIN_APPROVE`、`ADMIN_REJECT`、`ADMIN_ROLE_CHANGE`、`ADMIN_DISABLE`、`ADMIN_ENABLE`、`ADMIN_FEISHU_BIND`、`ADMIN_FEISHU_UNBIND`。

### 飞书扫码登录

不配置飞书时，后台只有账号密码登录；配齐三个 `HUB_FEISHU_*` 变量后，登录页左栏是飞书二维码、右栏是账号密码表单，两种方式同时显示（窄于 640 px 时上下排列，二维码在上）。

**在飞书开放平台准备应用**：

1. 在飞书开放平台创建「企业自建应用」，记下 App ID 和 App Secret。
2. 为应用开通「网页应用」能力。
3. 在应用的安全设置里登记「重定向 URL」，值与 `HUB_FEISHU_REDIRECT_URI` 完全一致，形如 `https://<后台域名>/admin/api/auth/feishu/callback`。
4. 把应用的「可用范围」只设为允许登录后台的人。不在可用范围内的人扫码，飞书会拒绝，页面提示「你不在这个飞书应用的可用范围内，请联系管理员」。可用范围是第一道防线，通过范围的人还要经管理员审批；平台不同步飞书通讯录，也不会随飞书离职自动停用账号，人员离开时请在「管理员」页停用对应账号。
5. 在 `.env` 里设置 `HUB_FEISHU_APP_ID`、`HUB_FEISHU_APP_SECRET`（也可以用 `HUB_FEISHU_APP_SECRET_FILE`）、`HUB_FEISHU_REDIRECT_URI`，重启后台。多实例部署时每个实例用同一组配置。

**部署要求**：

- 后台服务器要能出网访问 `open.feishu.cn`（用授权码换用户信息，超时 5 秒）；用户的浏览器要能同时访问飞书和后台；飞书的服务器不需要访问后台。
- **回调地址的主机必须与浏览器访问后台用的主机一致**。发起授权时下发的 state Cookie 只对当前主机有效，回调落在另一个主机上就带不过去，页面会提示「登录已失效，请重新扫码」。
- state Cookie 是签名的，不存储在实例内存里，多实例部署时任何一个实例收到回调都能校验。Cookie 名是 `hub_feishu_state_` 加 state 的前 12 个字符，同一个浏览器开了几个登录页时各自的 Cookie 互不覆盖，回调只清除自己那一个。HTTPS 请求下 Cookie 带 `Secure`。登录用的 `hub_admin` Cookie 仍是 `SameSite=Strict`，所以回调不依赖登录态：绑定飞书时，是谁在操作写在 state Cookie 里。

**登录页**：

- 二维码由页面动态加载飞书的二维码 SDK 渲染。SDK 8 秒内没加载完、加载出错或取授权地址失败时，左栏显示「二维码加载失败」和「在飞书页面登录」按钮（整页跳到飞书授权页，一定可用），右栏账号密码登录不受影响；内网或离线环境下 SDK 加载不了，就是走这条路径。
- 二维码和「在飞书页面登录」用的授权地址不同：飞书二维码 SDK 只接受旧版地址（`hub.feishu.qr-authorize-url`，默认 `https://passport.feishu.cn/suite/passport/oauth/authorize`），整页跳转（「在飞书页面登录」和账号菜单的「绑定飞书」）用新版地址（`hub.feishu.authorize-url`，默认 `https://accounts.feishu.cn/open-apis/authen/v1/authorize`）。「在飞书页面登录」每次点击都重新取授权地址；取不到时提示显示在左栏。
- 二维码约 5 分钟后失效。页面在前台时按真实时间满 5 分钟自动换新二维码；页面在后台时不刷新，回到前台时已满 5 分钟就立即换新（电脑休眠后同样如此）。自动换新失败（如断网）时显示「二维码已过期，点击刷新」，点击后重试。
- 扫码结果和错误会在登录页（绑定时在数据源页）显示提示，显示后参数从地址里清掉；跳转地址里只带下面的编码，不带授权码、令牌和任何细节：

| 扫码结果（`feishu=`） | 提示 |
|---|---|
| `applied` | 已提交申请，等待管理员审批 |
| `pending` | 申请正在审批中 |
| `rejected` | 申请未通过，请联系管理员 |
| `disabled` | 账号已停用，请联系管理员 |
| `bound` | 已绑定飞书，下次可以扫码登录 |

| 错误编码（`feishu_error=`） | 提示 |
|---|---|
| `state_mismatch` | 登录已失效，请重新扫码 |
| `code_invalid` | 二维码已过期或已使用，请重新扫码 |
| `no_permission` | 你不在这个飞书应用的可用范围内，请联系管理员 |
| `feishu_unavailable` | 暂时连不上飞书，请稍后再试或改用账号密码登录 |
| `pending_full` | 待审批的申请过多，请联系管理员 |
| `bind_conflict` | 这个飞书账号已绑定其他账号或已提交申请 |
| `bind_expired` | 绑定已失效，请重新登录后再绑定 |
| `too_many_attempts` | 尝试次数过多，请稍后再试 |
| `cancelled` | 已取消飞书授权 |

**飞书扫码的限流**：飞书扫码单独按客户端 IP 计数，不和密码登录共用，阈值与密码登录的 IP 维度相同（连续 20 次，锁定规则见「登录、退出与限流」）。

- 只有 state 校验通过（带着签名有效的 state Cookie，且与参数里的 state 一致）之后的失败才计数：换令牌失败（`code_invalid`、`no_permission`、`feishu_unavailable`）、`pending_full`、`bind_conflict`、`bind_expired`，以及飞书回调带其他 `error` 值（如 `server_error`，按 `feishu_unavailable` 计）。
- `state_mismatch`（不带 Cookie、Cookie 无效或 state 不符）不计数：这种请求谁都能伪造，计数的话任何人连发 20 次就能锁住一个出口 IP 的飞书登录。`too_many_attempts`（已被限流，不再请求飞书）和 `cancelled`（飞书返回 `error=access_denied`，即用户自己取消授权）也不计。
- 不计为失败：`pending`、`rejected`、`disabled` 这些正常结果，同事反复扫码查看审批进度不会把办公室的出口 IP 锁住；`applied` 和登录成功也不计。
- 飞书登录成功不会清零密码登录的计数，不能用飞书账号重置密码登录的限流。
- 同样依赖反向代理覆盖 `X-Forwarded-For`，见「必须放在会覆盖 X-Forwarded-For 的反向代理后面」。

**接口**（都免登录，除 `bind` 外）：

- `GET /admin/api/auth/feishu/config`：返回 `{"enabled":true}` 或 `{"enabled":false}`，登录页据此决定是否显示二维码。
- `GET /admin/api/auth/feishu/start?purpose=login|bind`：下发 state Cookie 并返回 `{"authorizeUrl":"…","qrAuthorizeUrl":"…"}`，前者给整页跳转用（新版地址），后者给二维码用（旧版地址），两个地址的 state 和 PKCE challenge 相同。未配置飞书返回 404；`purpose=bind` 需要已登录，未登录返回 401，账号没有密码或已绑定飞书返回 409「当前账号不能绑定飞书」；`purpose` 不是这两个值返回 400。
- `GET /admin/api/auth/feishu/callback`：飞书授权后的回调，总是 302 跳转，登录成功时同时下发登录 Cookie。

### 本地开发前端

后端跑在本机 8080 端口后：

```bash
cd hub-web
npm ci
npm run dev        # 默认 http://localhost:5173/admin/，/admin/api 代理到 http://localhost:8080
npm test           # 单元测试
npm run build      # 类型检查并构建到 hub-web/dist
```

`./mvnw verify` 会把 `hub-web/dist` 打进 `hub-server` 的 jar（需要先 `npm run build`）。

Element Plus 按需引入：页面里用到的组件和样式由构建插件自动引入。但单元测试里全局安装了 Element Plus，按需引入时漏注册的组件在单测里测不出来，**新增 Element Plus 组件后要在浏览器里回归一遍**。

## 客户端接入

令牌创建响应里的 `clientConfig` 就是下面这份配置，地址按请求的 Host 生成：

```json
{
  "mcpServers": {
    "mcp-hub": {
      "type": "http",
      "url": "https://<平台地址>/mcp",
      "headers": { "Authorization": "Bearer <个人令牌>" }
    }
  }
}
```

Claude Code 命令行：

```bash
claude mcp add --transport http mcp-hub http://localhost:8080/mcp --header "Authorization: Bearer <令牌>"
```

令牌无效、停用或过期时 `/mcp` 返回 401。

### 用 curl 手工验证 /mcp

`MODERN` 协议要求带 `MCP-Protocol-Version`、`Mcp-Method`（`tools/call` 还要带 `Mcp-Name`），请求参数里带 `_meta`：

```bash
TOKEN=<rawToken>
# 列出工具
curl -s -X POST $HUB/mcp -H "Authorization: Bearer $TOKEN" \
  -H 'Content-Type: application/json' -H 'Accept: application/json, text/event-stream' \
  -H 'MCP-Protocol-Version: 2026-07-28' -H 'Mcp-Method: tools/list' \
  -d '{"jsonrpc":"2.0","id":1,"method":"tools/list","params":{"_meta":{"io.modelcontextprotocol/protocolVersion":"2026-07-28","io.modelcontextprotocol/clientCapabilities":{}}}}'

# 查询
curl -s -X POST $HUB/mcp -H "Authorization: Bearer $TOKEN" \
  -H 'Content-Type: application/json' -H 'Accept: application/json, text/event-stream' \
  -H 'MCP-Protocol-Version: 2026-07-28' -H 'Mcp-Method: tools/call' -H 'Mcp-Name: sql_query' \
  -d '{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"sql_query","arguments":{"datasource":"my-mysql","sql":"SELECT 1 AS v"},"_meta":{"io.modelcontextprotocol/protocolVersion":"2026-07-28","io.modelcontextprotocol/clientCapabilities":{}}}}'
```

`STATELESS` 协议只看请求体：

```bash
curl -s -X POST $HUB/mcp -H "Authorization: Bearer $TOKEN" \
  -H 'Content-Type: application/json' -H 'Accept: application/json, text/event-stream' \
  -H 'MCP-Protocol-Version: 2025-11-25' \
  -d '{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"sql_query","arguments":{"datasource":"my-mysql","sql":"SELECT 1 AS v"}}}'
```

## 切换 MCP 协议（HUB_MCP_PROTOCOL）

默认 `MODERN`（2026-07-28 协议）。如果你使用的客户端还不支持这个协议版本，把 `.env` 里的 `HUB_MCP_PROTOCOL` 改为 `STATELESS`，然后在 `deploy` 目录执行 `docker compose up -d` 让容器重建即可；入口路径和令牌都不变。两种协议下工具集合和行为相同；`MODERN` 服务端会拒绝不带 `Mcp-Method` 头的旧式请求（错误 `Missing required header: Mcp-Method`），出现这个错误说明客户端还在用旧协议，需要切到 `STATELESS`。多实例部署时所有实例要用同一个值。

## 多实例部署

平台无状态，管理员登录态（签名 Cookie）和 MCP 请求状态都由 `HUB_MASTER_KEY` 派生，只要各实例的主密钥相同，就可以放在负载均衡后面，不需要会话保持。示例：两个实例加 nginx 轮询：

```bash
cd deploy
docker compose -f docker-compose.multi.yml up -d --build
# 入口是 http://localhost:8081（.env 里用 HUB_MULTI_PORT 修改）
```

多实例入口默认是 **8081**，与单实例的 8080 错开，所以两者可以同时运行，便于平滑切换：

- **单实例切到多实例**：在同一个 `deploy` 目录（同一个 compose 项目名，共用同一个 MySQL 和数据卷，数据保留）执行上面的命令，多实例在 8081 起来时单实例仍在 8080 工作；确认可用后执行 `docker compose -f docker-compose.multi.yml up -d --remove-orphans` 移除单实例。想让入口回到 8080，在 `.env` 里设 `HUB_MULTI_PORT=8080` 后再执行一次 `docker compose -f docker-compose.multi.yml up -d`，并相应修改客户端配置。
- **多实例切回单实例**：`docker compose -f docker-compose.multi.yml down`（不加 `-v`，保留数据），再 `docker compose up -d`。
- 示例 nginx 固定为 `nginx:1.30`，**自建时请用 1.30 及以上**：配置里用了动态解析（`resolver 127.0.0.11` 加 upstream 的 `resolve` 参数，开源版从 1.27.3 起支持），实例容器重建换了 IP 后 nginx 约 10 秒内自动跟上，不用重启；实例还没启动时 nginx 也能启动。读超时 `proxy_read_timeout 360s`，自建负载均衡的读超时也不要小于这个值，否则长查询会被代理先断开。

### 多实例注意事项

- 数据源配置的传播有延迟：每个实例每约 5 秒从库里刷新一次数据源配置。新增、修改或停用数据源后，处理该管理请求的实例立即生效，请求落到其他实例时最长约 5 秒内可能失败（数据源尚不存在）或仍按旧配置执行；遇到这种情况重试一次即可。
- 令牌的停用、启用、过期、关联账号和权限变更没有这个延迟：每个请求都实时查库校验，所有实例立即生效。
- `docker-compose.multi.yml` 的两个实例和 MySQL 共用 `deploy/.env`：`HUB_MASTER_KEY`、`HUB_MCP_PROTOCOL` 等对两个实例相同，使用自带的 MySQL 时 `HUB_DB_URL` 必须是 `jdbc:mysql://mysql:3306/mcp_hub` 这种指向 compose 服务名 `mysql` 的地址（`.env.example` 的默认值即是）。
- 示例里的单个 nginx 和单个 MySQL 都是单点。生产环境请使用外部的高可用数据库（把 `HUB_DB_URL`、`HUB_DB_USER`、`HUB_DB_PASSWORD` 指向它，并去掉 compose 里的 `mysql` 服务），并用自己的高可用负载均衡替换示例 nginx，保留覆盖 `X-Forwarded-For` 的配置。

### 必须放在会覆盖 X-Forwarded-For 的反向代理后面

审计里的客户端 IP、后台登录和飞书扫码的限流都按客户端 IP 计。取法：

- 连接地址属于可信代理（`HUB_TRUSTED_PROXIES`，默认本机和私有网段）时，读 `X-Forwarded-For`，从右往左跳过可信代理的地址，取第一个不属于可信代理的地址；整串都是可信代理时取最左边的。
- 连接地址不属于可信代理时，忽略 `X-Forwarded-For`，直接用连接地址。
- `X-Forwarded-For` 里的地址不能带端口（如 `203.0.113.7:5000`）：带端口的段不是 IP，会被当作不可信地址，原样当成客户端 IP；代理要只写 IP（nginx 的 `$remote_addr` 就是）。
- 默认值把私有网段都当成可信代理，所以同一内网里能直连平台端口的机器仍能伪造这个请求头；平台前面的代理地址固定时，请把 `HUB_TRUSTED_PROXIES` 收窄到代理自己的地址。

因此：

- 对外提供服务时，平台必须部署在反向代理之后，代理要用连接地址**覆盖** `X-Forwarded-For`，不能追加；`deploy/nginx.conf` 里是 `proxy_set_header X-Forwarded-For $remote_addr;`。
- 不要把平台端口直接暴露给不可信网络，否则调用方可以伪造审计 IP，还能绕过后台登录限流（按 IP 计数，见「登录、退出与限流」）。示例 compose 只把端口绑定在 `127.0.0.1`。
- 要对外提供 HTTPS，请在代理上终止 TLS 并传 `X-Forwarded-Proto`，管理员 Cookie 会据此带上 `Secure`。

## 健康检查与运行

- `GET /actuator/health` 不需要令牌，只暴露 `health` 一个端点，且不返回组件明细。另有就绪探针 `/actuator/health/readiness` 和存活探针 `/actuator/health/liveness`，负载均衡和 Kubernetes 的就绪检查建议用 readiness：它还看数据源配置最近一次从库里刷新是否成功，平台库不可用导致刷新失败时变为 DOWN（根 `/actuator/health` 同样会 DOWN）。启动时在开始接请求之前先同步加载一次数据源配置。
- 开启健康检查明细时，数据源刷新失败只显示异常类型。排查平台库连接请查服务端日志。关闭数据源连接失败时记录数据源 ID 和异常类型，避免旧连接的凭据出现在异常消息中。
- JVM 时区固定为 UTC，连接平台数据库时会话时区也固定为 UTC；接口返回的时间都是带 `Z` 的 ISO-8601。

### 镜像

- 以数字用户 `10001:10001` 运行（Kubernetes 的 `runAsNonRoot` 只认数字用户），监听 8080。
- 按 Spring Boot 的分层解包：第三方依赖、启动器、快照依赖、应用各占一层，`/app` 下是解包后的目录（不再是单个 `hub-server.jar`），启动类是 `JarLauncher`。只改代码时只有约 1.7 MB 的应用层变化，拉取和推送只传这一层。
- JVM 参数：`-XX:MaxRAMPercentage=75 -XX:+UseG1GC -XX:+ExitOnOutOfMemoryError`，堆上限按容器内存的 75% 计算；内存耗尽时 JVM 直接退出，由容器的重启策略拉起。需要额外的 JVM 参数时用 `JAVA_TOOL_OPTIONS`。
- **自定义 CA**：设置 `USE_SYSTEM_CA_CERTS=1`，并把 `*.crt` 挂到容器的 `/certificates/`。启动时由基础镜像的入口脚本在 `/tmp` 生成临时信任库，再通过 `JAVA_TOOL_OPTIONS` 交给 JVM（日志里会出现 `Picked up JAVA_TOOL_OPTIONS`）；只影响 JVM，不更新系统证书库。要求 `/tmp` 可写（只读根文件系统时给 `/tmp` 挂 tmpfs），证书多时启动多几秒。

### compose 的资源与停机

- hub 默认内存上限 `mem_limit: 1g`，可在 `.env` 里用 `HUB_MEM_LIMIT` 调整（如 `2g`），负载大时请调大，否则可能因内存耗尽退出重启。容器日志按 10 MB × 5 个文件轮转。
- **停机等待 30 秒**：两个 compose 文件里的 hub 服务都设了 `stop_grace_period: 30s`。平台停机时，关闭数据源连接池最多等 20 秒，把剩余的审计写进库最多等 10 秒；Docker 默认只等 10 秒就强制结束进程，审计可能丢失、连接池来不及正常断开。Kubernetes 请相应设置 `terminationGracePeriodSeconds`。停机时如果还有长查询在执行，Web 层会先等这些请求结束，30 秒到了仍会被强制结束。

### 排障：服务卡住时取线程转储

平台的请求跑在虚拟线程上，普通的 `jstack` 和 `kill -3` 看不到它们。用 `jcmd <pid> Thread.dump_to_file -format=json <文件>` 取线程转储，能包含虚拟线程。运行镜像只带 JRE、没有 `jcmd`，可以临时起一个 JDK 25 的容器，共享 hub 容器的进程空间来执行：

```bash
# 容器名按实际修改（docker compose ps 查看）；hub 进程在容器里是 1 号进程
docker run --rm --pid=container:deploy-hub-1 --user 10001:10001 --entrypoint jcmd \
  eclipse-temurin:25-jdk 1 Thread.dump_to_file -format=json /tmp/threads.json
docker cp deploy-hub-1:/tmp/threads.json .
```

转储文件写在 hub 容器的 `/tmp` 里；再次转储到同一文件时加 `-overwrite`。

## 已知局限（汇总）

各节「已知局限」里的要点，汇总在这里，细节以各节为准：

- **升级**：不能滚动升级，必须先停掉全部旧实例；升级后不能直接回滚，回滚要连同升级前的备份一起恢复；迁移 V2、V3 被中断时要手工 `flyway repair` 并检查已执行的语句；V5 删除了旧的授权表，升级后要重新配置权限（见「从旧版本升级」）。
- **ClickHouse** 只支持读取，客户端超时和结果行数限制无法代替服务端资源配额，详见 [ClickHouse 的限制](#clickhouse-的限制)。
- **MySQL、达梦**：
  - MySQL 驱动流式读取仍会把整行收进内存，大字段请用 `SUBSTRING` 分段查询；达梦的 TEXT、LONGVARCHAR 也整段读入。
  - 脱敏防无意泄露、不防蓄意绕过。对列做运算或函数后再起别名、在派生表或 CTE 里起别名、把敏感列放在 `UNION` 的后续分支中都可能绕过脱敏（见「脱敏（MySQL、达梦）」）。
  - 带括号的嵌套 JOIN 被拒绝，超长的混合条件仍可能校验较慢（见「SQL 护栏的写法限制」）。
  - 生产环境开启预检时，只授权了视图的账号会因 MySQL 1345 被拒（见「执行计划预检」）。
  - 达梦不做执行计划预检，没有会话级执行时间上限。以 `sp_`、`sf_` 开头的列名会被拒绝，指向系统对象的同义词无法识别。适用版本和实测范围见[达梦实库验证](#达梦实库验证)。
- **Redis**（见「Redis 数据源」）：
  - 元素大小差异很大时，按 `MEMORY USAGE` 抽样的估算可能低估，只靠连接层兜底中止；`MEMORY USAGE` 不可用时只靠元素个数上限。
  - 连接层兜底只防内存，不减少网络传输：超大回复仍要从服务端传完再丢弃，调用可能先超时。
  - `SCAN` 的 `MATCH` 要再转义一层（匹配一个字面反斜杠要写 4 个）；`HSCAN` 等的 `MATCH`、字段名、成员不解码。
  - 二进制 value 只返回长度，不返回内容。
  - 集群拓扑变化时 `SCAN` 报错，需要从 0 重新扫描；在同一次扫描的两页之间发生拓扑变化时仍可能漏扫个别 key。
  - 值的字节恰好等于平台内部的哨兵值时会被误报为超过读取上限（概率可以忽略）。
- **Nacos**（见「Nacos 数据源」）：
  - 脱敏防无意泄露、不防蓄意绕过：键名不像密钥、键名和值分开写、带点的 Hadoop 名、行内未加引号的值遇到分隔符就结束等写法的密钥会原样返回；另有几种写法会多遮。
  - 收到 403 后会记住令牌，令牌失效（如服务端换了签名密钥）时要等本地缓存到期或遇到 401 重登后才恢复。
  - 主机名不能含下划线；单行超过 1 MB 的配置返回空内容；Nacos 2.x 的配置列表仍会在网络上传输每个配置的完整内容。
- **Loki** 仅支持只读查询，按数据源授权。标签和日志文本的自动脱敏无法覆盖所有敏感内容，详见 [Loki 数据源](#loki-数据源)。
- **RocketMQ** 通过 NameServer 与 Broker 查询普通主题。消息查询依赖索引，须指定业务 Key 或客户端消息唯一 ID。
- **Tempo 和 SkyWalking** 的搜索分别返回链路和片段。查询详情需要处理采样、跨度不完整和返回大小限制，详见 [五个只读工具](#五个只读工具)。
- **XXL-JOB** 查询调度中心的 MySQL 数据，执行结果消息需单独开启。详见 [XXL-JOB 数据源](#xxl-job-数据源)。
- **Kafka** 按单分区和固定位点窗口读取，自动脱敏无法覆盖任意业务文本。**Prometheus** 按整个数据源授权，查询的起止跨度限制无法约束 PromQL 内部回看区间。
- **数据权限与写操作**（见「按人分配数据权限」）：
  - 只支持 MySQL 的 `INSERT ... VALUES`、单表 `UPDATE`、单表 `DELETE`；不支持 DDL、`REPLACE`、`INSERT ... SELECT`、`ON DUPLICATE KEY UPDATE`、多表写、多语句；达梦、ClickHouse、Redis、Nacos、Loki、Kafka、Prometheus、RocketMQ、Tempo、SkyWalking、XXL-JOB 均为只读。
  - 「不带 WHERE」只做静态判断：常量条件和无法判断的常量都算不带 WHERE，不覆盖所有数学恒等式；`LIMIT` 不算 `WHERE`。
  - 影响行数是驱动返回的匹配行数，超过上限时整条回滚；无索引的大范围写靠执行前预检挡，预检关闭的数据源（非生产默认）只靠影响行数上限。
  - 没有权限模板，也没有表级、列级权限；不管理数据库账号本身，数据库账号的写权限要自己授予。
- **管理后台**：
  - 登录限流按登录名只延迟、不限总次数，防暴力破解依赖反向代理覆盖 `X-Forwarded-For`（见「登录、退出与限流」）。
  - 大量并发登录时一次登录要几秒，等不到限流事务时返回「登录繁忙」（见「登录、退出与限流」）。
  - 忘记密码需要手工改库重置（见「登录、退出与限流」）。停用账号可在「管理员」页操作。
  - 测试连接的写权限提示只覆盖 MySQL，且查不出授予了但没有激活的角色（见「测试连接的写权限提示」）。
- **多实例**：数据源配置变更最长约 5 秒后才传到其他实例；示例里的 nginx 和 MySQL 是单点（见「多实例部署」）。

## 构建与测试

需要 JDK 25 和 Docker。集成测试用 Testcontainers 启动 MySQL、ClickHouse（`clickhouse/clickhouse-server:25.8`）、Redis、Nacos 2.x/3.x（`nacos/nacos-server:v2.5.5`、`v3.3.1`）、Loki（`grafana/loki:3.7.11`）、Kafka（`apache/kafka:4.4.0`）、Prometheus（`prom/prometheus:v3.5.1`）、RocketMQ（`apache/rocketmq:5.3.3`）、Tempo（`grafana/tempo:2.10.10`）以及 SkyWalking OAP（`apache/skywalking-oap-server:10.4.0`，测试存储为 `postgres:16-alpine`）。单独验证 XXL-JOB 可运行 `./mvnw -pl hub-connector-xxljob -am verify`，使用 MySQL 8.4 和两种名称列的测试表。只验证链路连接器可运行 `./mvnw -pl hub-connector-trace -am verify`。只验证 RocketMQ 可运行 `./mvnw -pl hub-connector-rocketmq -am verify`。可用 `./mvnw -pl hub-connector-kafka,hub-connector-prometheus -am verify` 单独验证 Kafka 和 Prometheus。只验证 ClickHouse 可运行 `./mvnw -pl hub-connector-clickhouse -am verify`。只验证 Loki 连接器时可运行 `./mvnw -pl hub-connector-loki -am verify`。

本地构建完整应用时，先用 Node.js 24 构建管理后台，再打包 Java 服务。Maven 会把 `hub-web/dist` 里的前端资源一起放入 `hub-server/target/hub-server.jar`。

```bash
npm --prefix hub-web ci
npm --prefix hub-web test
npm --prefix hub-web run build
./mvnw clean verify
```

达梦集成测试需另外配置 `HUB_DM_TEST_URL`、`HUB_DM_TEST_USER` 和 `HUB_DM_TEST_PASSWORD`。缺少 URL 时会跳过，不能据此认定达梦验证通过。请核对 `DmConnectorIT` 和 `DmConnectorContractIT` 的 Failsafe 报告，确认测试已执行且没有跳过、错误或失败。详见[达梦实库验证](#达梦实库验证)。

## 使用许可

MCP Hub 的原创代码和文档采用 [PolyForm Noncommercial License 1.0.0](LICENSE)。以下为使用说明，具体条款以许可证原文为准。

- 可以为非商业目的学习、部署、修改和分享本项目，例如个人学习或无商业计划的实验。许可证还明确允许教育机构、公共研究机构等列明的组织使用。
- 将本项目或修改版用于企业日常经营、商业产品集成或收费托管等商业用途，须事先另行取得权利人授权。免费提供给最终用户并不自动代表用途属于非商业性质。
- 分发时，请向接收者提供许可证全文或[官方链接](https://polyformproject.org/licenses/noncommercial/1.0.0)，并保留下方的版权声明。

Required Notice: Copyright (c) 2026 kichow

第三方组件遵循各自的许可。仓库中的 Apache Maven Wrapper 3.3.4 脚本（`mvnw`、`mvnw.cmd`）由 Apache Software Foundation 提供，适用 [Apache License 2.0](LICENSES/Apache-2.0.txt)。
