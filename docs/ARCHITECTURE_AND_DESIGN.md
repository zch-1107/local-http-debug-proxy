# 架构设计深度说明（第 8 节重点评审问题全解）

本文档针对需求说明书第 8 节提出的 **16 个重点评审问题** 及 **登录态复用方案** 进行逐项深度分析，并说明本项目中 Python 3 与 Java 8 两个版本对应的工程落地方式。

---

## 一、16 个边界与架构评审问题分析

### 1. Python 标准库 `HTTPServer` 是否适合实现该代理？是否应使用 `ThreadingHTTPServer`？

- **原生单线程 `http.server.HTTPServer` 不适合**：它在单个主循环中串行处理请求，只要测试环境或本地接口出现一个慢请求（例如 5 秒超时或断点调试暂停），整个代理会完全阻塞，连静态资源请求都无法响应。
- **为何不直接无条件使用 `ThreadingHTTPServer`**：
  1. `ThreadingHTTPServer` 在 **Python 3.7** 才正式加入标准库，若目标 Linux 服务器仅预装 Python 3.6（如部分 CentOS/RHEL 7/8 镜像），直接导入会报错 `ImportError`；
  2. `ThreadingMixIn` 默认每次请求创建一个新线程，无并发上限保护，异常流量或循环请求下可能瞬间耗尽线程与文件描述符。
- **本项目方案**：继承 `http.server.HTTPServer` 实现 `BoundedPooledHTTPServer`，内置 `concurrent.futures.ThreadPoolExecutor` 与 `threading.BoundedSemaphore(worker_threads + max_pending_requests)`，既兼容 Python 3.6+，又实现了有界并发、快速 `503` 过载保护及优雅停机等待。

---

### 2. Java 8 的 `HttpServer` + `HttpURLConnection` 是否适合实现？

- **适合作为零依赖基础框架，但存在三个必须处理的 JDK 8 陷阱**：
  1. **受限请求头限制**：`HttpURLConnection` 默认禁止手动覆盖 `Host`、`Connection` 等受限头。必须在初始化 `HttpURLConnection` 类之前执行 `System.setProperty("sun.net.http.allowRestrictedHeaders", "true")`（本项目在 `Main` 静态代码块、`main()` 首行以及 `start.sh` JVM 参数三重保障）。
  2. **不支持 `PATCH` 及部分方法带请求体**：`HttpURLConnection.setRequestMethod("PATCH")` 会直接抛出 `ProtocolException: Invalid HTTP method: PATCH`，且对带 body 的 `DELETE`/`OPTIONS`/`GET` 兼容性差。
  3. **默认全局代理与自动重定向**：若环境变量存在 `http_proxy`，`URL.openConnection()` 会错误走代理；且默认开启重定向跟随（`followRedirects=true`）会导致 302 被内部消化而非透传给浏览器。
- **本项目方案**：
  - 在 `HttpUrlConnectionUpstreamClient` 中显式使用 `url.openConnection(Proxy.NO_PROXY)` 并设置 `setInstanceFollowRedirects(false)`；
  - 新增纯 JDK 8 `SocketUpstreamClient`（不依赖任何外部库），默认 `upstream.client=auto` 模式下常规请求走 `HttpURLConnection`，`PATCH` 及带 body 的 `DELETE`/`OPTIONS`/`GET`/`HEAD` 自动切换至 `SocketUpstreamClient`；也可设置 `upstream.client=socket` 全量使用原生 Socket。

---

### 3. 如何正确处理多条 `Set-Cookie`？

- **常见错误**：使用普通 `dict` 或 `Map<String, String>` 存响应头，或者调用 `HttpExchange.getResponseHeaders().set("Set-Cookie", ...)`，会导致多条 `Set-Cookie` 被覆盖或被逗号错误拼接（Cookie 中的 `Expires=Sun, 06 Dec...` 本身就包含逗号，严禁合并）。
- **本项目方案**：
  - **Python 版**：调用 `list(resp.headers.items())`（`http.client.HTTPMessage.items()` 会完整返回重复头列表），循环逐条调用 `self.send_header(name, val)`。
  - **Java 版**：通过 `conn.getHeaderFieldKey(i)` / `conn.getHeaderField(i)`（从 `i = 1` 开始逐项遍历）或原生 Socket 逐行解析存入 `List<HeaderEntry>`，回写客户端时使用 `exchange.getResponseHeaders().add(name, val)`（而非 `.set`）。

---

### 4. 如何正确处理 `Connection`、`Transfer-Encoding`、`Content-Length` 等 HTTP 头？

- **Hop-by-hop 头严禁直接透传**：固定剥离 `Connection`、`Keep-Alive`、`Proxy-Authenticate`、`Proxy-Authorization`、`TE`、`Trailers`、`Transfer-Encoding`、`Upgrade`、`Proxy-Connection`；同时解析报文自身所有 `Connection` 头中的逗号分隔字段（如 `Connection: keep-alive, x-internal-hop`），把这些被点名的自定义头也一并加入本跳剥离列表。
- **Framing 冲突检测（防 Request Smuggling）**：
  - 请求同时出现 `Transfer-Encoding` 与 `Content-Length` -> 直接拒绝并返回 `400 Bad Request`；
  - 多条 `Content-Length` 数值不一致或含非数字 -> 返回 `400 Bad Request`；
  - 无法识别的 `Transfer-Encoding`（末级编码非 `chunked`） -> 返回 `400 Bad Request`。
- **出站端重算 Framing**：根据实际转发方式显式生成唯一的 `Content-Length` 或 `Transfer-Encoding: chunked`，同时代理下游统一强制 `Connection: close`，彻底避免连接池与分块边界错乱。

---

### 5. 如何处理 chunked 请求体和 chunked 响应？

- **Python 版**：
  - **chunked 请求体**：实现 `iter_chunked_request_body()` 流式逐行读取十六进制 chunk 长度，按最高 64 KiB 分片从 `self.rfile` 读取并实时封装为 chunk 帧通过 `conn.send()` 写入上游，同时累计真实解码字节数校验 `max_body_bytes`；超限立即关闭上游 socket（不发送 `0\r\n\r\n`）并返回 `413`。
  - **chunked 响应体**：使用 `resp.read1(65536)`（避免 `read(65536)` 攒满缓冲区导致的延迟）实时获取解码后的分片，立即重新封装为 HTTP chunk 帧写入客户端并 `flush()`。
- **Java 版**：
  - `com.sun.net.httpserver.HttpServer` 对入站 `Transfer-Encoding: chunked` 请求会在 `exchange.getRequestBody()` 内透明解码。转发阶段通过 `setChunkedStreamingMode(8192)` 或 `SocketUpstreamClient` 按 64 KiB 分片实时重编码发出；
  - 响应阶段当上游为 chunked 或未提供 `Content-Length` 时，调用 `exchange.sendResponseHeaders(status, 0L)`（通知 `HttpServer` 开启 chunked 输出），每读到一片数据立即写入并 `flush()`。

---

### 6. 如何支持大请求体、大响应体，避免全部加载到内存？

- 全链路采用 **固定 64 KiB 缓冲区流式拷贝**，绝不使用 `read()` / `readAllBytes()` / `ByteArrayOutputStream` 缓存完整报文；
- 对响应体可通过 `max_response_body_bytes`（默认 `0` 表示流式不限大小）与请求体 `max_body_bytes`（默认 10 MiB，支持自定义或设 `0` 不限制）分别进行流控；
- `max_body_bytes` 对已知 `Content-Length` 在连接上游之前直接拦截返回 `413`；对 `chunked` 请求在流式读取过程中实时累加拦截。

---

### 7. 如何正确处理 HTTP 301、302、307、308 重定向？

- 代理本身**绝不**自动跟随重定向（Python `http.client` 默认不跟随；Java 显式设置 `setInstanceFollowRedirects(false)`），必须将 3xx 状态码与响应头原样交给浏览器处理，以保持前端或单点登录跳转逻辑。
- **内网地址漏出修正（`rewrite_location=true`）**：当测试环境或本地服务返回的 `Location` 恰好把自身内网地址写成了绝对 URL（如 `Location: http://10.10.10.20/login` 或 `Location: http://127.0.0.1:8080/home`）时，代理自动将其前缀替换为 `http://<浏览器当前Host>`，保留后续路径与查询串；而相对路径（`/login`）和外部第三方域名（如 `https://sso.company.com/...`）则完全保持不变。

---

### 8. `Set-Cookie` 中的 `Domain`、`Path` 是否需要重写？

- **回源（`UPSTREAM`）响应**：`Set-Cookie` 原样透传，不做修改（测试环境本身就按测试域名下发）。
- **本地（`LOCAL`）响应**：
  - **`Domain` 属性**：若本地服务返回了 `Domain=127.0.0.1` 或 `Domain=localhost`（含前导点 `.localhost`），浏览器访问 `test.example.com` 时会拒收该 Cookie。开启 `rewrite_local_cookie_domain=true` 后，代理会自动移除指向本地回环地址的 `Domain=` 属性，使其成为当前访问域名的 Host-only Cookie；
  - **`Path` 属性**：默认保留不变。若浏览器下发的 Cookie 原先限定了原 API 子路径且恰好被剥离了前缀，由于我们保留 `/_web_argm/` 仅针对局部接口，一般业务登录 Cookie 的 `Path` 均为 `/`（根路径），无需重写 `Path` 即可覆盖所有路径。

---

### 9. 本地服务是否需要保留原始 `Host`？

- 提供灵活的 `local_host_header_mode` / `local.host.mode` 配置项：
  - **`target`（默认）**：转发本地时把 `Host` 设为本地目标地址（如 `127.0.0.1:8080`），最适合多数 Java 原生 `HttpServer`/Tomcat 默认虚拟主机配置；
  - **`preserve`**：保留浏览器原始 `Host`（如 `test.example.com`），适合本地服务代码内根据 `Host` 头校验租户/签名或生成回调链接的场景；
  - **自定义字符串**：例如直接写死 `localhost:8080`。
- 无论本地 `Host` 如何配置，只要开启 `add_forwarded_headers=true`，代理均会附加 `X-Forwarded-Host`、`X-Forwarded-For`、`X-Forwarded-Proto`。

---

### 10. 如何保证 `Cookie` 和 `Authorization` 不被泄漏？

1. **禁止日志落盘**：访问日志仅输出方法、脱敏后的路径、路由去向、目标地址、状态码、耗时与错误摘要，**绝不记录任何请求/响应头或报文体**；
2. **查询参数脱敏**：路径及目标 URL 中的 `token`、`access_token`、`password`、`secret`、`jsessionid` 等敏感查询参数在写入日志前自动替换为 `***`；
3. **默认仅监听 `127.0.0.1` + 静态路由白名单**：只向配置文件静态指定的本地与测试环境 IP 发送流量，不开放任意域名转发（防 SSRF 凭据外泄）。

---

### 11. 如何避免回源请求再次进入本地代理，造成循环？

三重防御闭环：
1. **强制真实 IP 回源**：配置校验阶段默认（`allow_upstream_hostname=false`）禁止 `upstream_base` 填域名，强制要求填入 DNS 事前解析出的真实 IP；
2. **启动自环检测**：启动时比对 `listen_host:listen_port` 与所有 `upstream_base`/`local_base` 的归一化地址（含 `0.0.0.0`、回环网段 `127.0.0.0/8`、`::1`、`localhost`），命中自环直接拒绝启动；
3. **运行时环路检测头**：每次转发追加唯一实例标识到 `X-Debug-Proxy-Loop`，若在入站请求中检测到自身实例 ID 或经过的代理跳数 `>= max_proxy_hops`，立即阻断并返回 `508 Loop Detected`。

---

### 12. 如何支持多个测试域名和多个 API 前缀？

- 配置结构设计为 `routes -> local_rules` 两级模型，向后兼容单域名扁平配置；
- **多域名分发**：根据请求 `Host` 头匹配对应 `RouteConfig`（支持精确 `host:port` 与忽略端口的 `host` 匹配；多路由模式下默认开启 `strict_host_check=true`，未知 `Host` 返回 `421 Misdirected Request`）；
- **多前缀优先级**：同一域名下的多个 `local_rules` 在加载时按规范化前缀长度**降序排列**（Longest-Prefix-Match），且严格在 `/` 路径段边界匹配（`/_web_argm/` 不会误匹配 `/_web_argm_test/`）。

---

### 13. 如何实现代理的平滑启动、停止和异常恢复？

- **启动检查**：`start.sh` 校验运行时环境、检测并清理僵死 PID 文件、自动按需编译 Java 源码、后台启动并主动探测端口就绪；若绑定失败（如 80 端口无权限）立即清理 PID 并输出日志尾部与提权提示；
- **优雅停止**：`stop.sh` 先发送 `SIGTERM`，Java 触发 `ShutdownHook`（`server.stop(5)` 等待在途请求处理完毕并关闭线程池），Python 触发 `server.shutdown()` 并等待 `executor.shutdown(wait=True)`，超时 10 秒才强制 `SIGKILL`；
- **单请求异常隔离**：每个请求在工作线程内被完整 `try/catch` 包裹（细粒度捕获超时 `504`、连接/协议异常 `502`、客户端断开静默处理、未预期内部异常 `500`），且使用 `responseStarted` 标记防止在已发出响应头后重复写错乱报文，确保单个异常请求绝不会拖垮整个代理进程。

---

### 14. 是否需要支持 `OPTIONS` 和跨域预检请求？

- **必须透明支持**：虽然浏览器访问同一测试域名通常同源，但在混合嵌入跨域页面或自定义请求头触发预检时，浏览器会发送 `OPTIONS` 请求。代理完整支持 `OPTIONS` 方法并按前缀规则路由透传 `Origin`、`Access-Control-Request-Method`、`Access-Control-Request-Headers` 及后端返回的 `Access-Control-Allow-*` 响应头。

---

### 15. 如何处理 WebSocket、SSE 等长连接？当前是否应该明确不支持？

- **应该明确不支持**，避免在无状态轻量联调工具中引入不可控连接泄漏与复杂的双工帧中继状态机：
  - **WebSocket**：主动识别 `Upgrade: websocket` 并立即返回 `501 Not Implemented` 和清晰的 JSON 错误说明，让开发者秒级定位，而非静默退化成普通 HTTP 导致诡异超时；
  - **SSE**：流式透传机制虽然具备分片即时 `flush()` 能力，但受限于 `request_timeout_seconds` 超时与短连接设定，长驻推送会在超时后中断。已在 README 中明确列出不支持长连接与 WebSocket。

---

### 16. 如何保证 Python 版与 Java 8 版的行为一致？

通过以下三项机制保证双版本等价：
1. **统一规格与状态码映射**：相同的路由算法（段边界最长前缀）、相同的 Hop-by-hop 与 Framing 规则（`400` 冲突、`405` CONNECT、`413` 超大、`421` 未知 Host、`501` WS、`502` 后端不可达、`504` 超时、`508` 环路）、相同的日志格式与脱敏键集合；
2. **统一双模式测试套件验证**：[tests/test_proxy_suite.py](tests/test_proxy_suite.py) 使用完全相同的 20+ 组端到端测试用例，先后驱动 Python 3 版本、Java 8 `auto` 模式、Java 8 `socket` 模式运行并逐项比对响应状态码、响应头、多 `Set-Cookie`、响应体字节 SHA-256 及脱敏日志输出。

---

## 二、登录态复用的前提与限制说明

在透明代理联调场景中，浏览器地址栏始终是 `http://test.example.com`，因此**浏览器会自动带上测试环境域名的全部 Cookie**，代理也会原样传给本地 Java 服务。但是否能直接跳过登录取决于后端鉴权体系：

| 测试环境鉴权架构 | 本地服务能否直接复用登录态 | 所需配合措施 |
|---|---|---|
| **无状态 Token（JWT / 签名 Cookie / Header Token）** | **可直接复用** | 本地 Java 服务配置与测试环境一致的验签密钥 / 公钥即可 |
| **集中式会话存储（共享 Redis / 统一认证中心）** | **可复用（需网络互通）** | 本地 Java 服务的 `application/config` 连接测试环境的同一套 Redis（或认证中心校验接口） |
| **测试环境单机 JVM 内存 Session（如默认 `HttpSession`）** | **无法仅靠代理复用** | Cookie 中的 `JSESSIONID` 在本机 Java 进程内存中找不到对应会话对象；需测试环境改为共享 Redis Session，或在本地调试期间临时关闭该接口登录校验/Mock 当前用户 |
