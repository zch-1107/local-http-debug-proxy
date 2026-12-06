# Linux 本地 HTTP 透明反向代理联调工具（Python 3 & Java 8 双实现）

零第三方依赖、无需安装外部组件、开箱即用的 Linux 本地 HTTP 透明联调代理工具。同时提供 **Python 3 标准库版本** 与 **JDK 8 原生 API 版本**，两者功能、配置语义、协议处理和安全基线保持一致。

---

## 目录

1. [需求理解和技术可行性分析](#1-需求理解和技术可行性分析)
2. [推荐总体架构](#2-推荐总体架构)
3. [Python 3 实现方案](#3-python-3-实现方案)
4. [Java 8 实现方案](#4-java-8-实现方案)
5. [两套方案的核心代码与目录结构](#5-两套方案的核心代码与目录结构)
6. [HTTP 协议兼容性分析](#6-http-协议兼容性分析)
7. [安全性分析](#7-安全性分析)
8. [配置文件设计](#8-配置文件设计)
9. [启动、停止和状态管理设计](#9-启动停止和状态管理设计)
10. [测试方案](#10-测试方案)
11. [Python 与 Java 8 方案对比](#11-python-与-java-8-方案对比)
12. [推荐最终采用的方案与扩展建议](#12-推荐最终采用的方案与扩展建议)

---

## 1. 需求理解和技术可行性分析

### 1.1 核心痛点与目标

在测试环境联调场景中，前端代码与原有 Java 后端服务均已部署在测试环境，浏览器通过测试域名（如 `http://test.example.com`）访问系统。开发人员修改局部接口后，每次打包部署到测试环境耗时较长，因此希望：

- 浏览器**继续访问原测试域名**，**不修改前端代码**，也**不修改现有业务 Java 服务代码**；
- 仅将特定调试前缀（如 `/_web_argm/`）的请求剥离前缀后透明转发到本机调试 Java 服务（如 `127.0.0.1:8080`）；
- 登录、配置、静态资源及其他未匹配接口继续透明回源到**测试环境真实 IP**，并保留原始 `Host` 请求头；
- 尽可能沿用测试环境原有登录态，同时支持通过 `start.sh` / `stop.sh` 秒级切换联调模式；
- 运行环境严格受限：**Linux + JDK 8、不可联网下载依赖、不允许安装 Nginx/OpenResty 等第三方软件、Python 环境可能不存在**。

### 1.2 技术可行性结论

- **双版本零依赖完全可行**：
  - **Java 8**：利用 JDK 8 内置的 `com.sun.net.httpserver.HttpServer` + `ThreadPoolExecutor` 作为监听端，结合 `HttpURLConnection` 与纯 `java.net.Socket` HTTP/1.1 客户端完成透明回源与流式透传，无需任何第三方 JAR，且必装 JDK 8 的开发/测试机即可通过 `javac` 直接编译运行。
  - **Python 3**：利用 Python 3 标准库 `http.server`、`http.client`、`concurrent.futures.ThreadPoolExecutor` 与 `ipaddress` 模块即可完成同等能力的并发流式 HTTP 反向代理，无需 `pip`。
- **关键风险与约束前置识别**：
  1. **回源循环风险**：修改 `/etc/hosts` 将 `test.example.com` 指向 `127.0.0.1` 后，若代理回源仍使用域名，DNS 解析会再次落回代理自身形成死循环。因此**配置中必须使用测试环境真实 IP**（启动时强制校验，默认拒绝域名回源），且附加 `X-Debug-Proxy-Loop` 跳数检测头。
  2. **80 端口特权绑定**：Linux 非 root 进程默认无法绑定 80 端口。可通过 `sudo`、`setcap`、`iptables` 端口重定向或修改访问端口解决（详见 [DEPLOYMENT.md](docs/DEPLOYMENT.md)）。
  3. **Java `HttpURLConnection` 限制**：JDK 默认禁止覆盖 `Host`、`Connection` 等受限请求头，且不支持 `PATCH` 及带请求体的 `DELETE`/`OPTIONS`。本方案通过启动参数/静态代码块开启 `sun.net.http.allowRestrictedHeaders=true`，并内建纯 `SocketUpstreamClient` 处理 `PATCH` 及带体请求，或配置全量走 `Socket` 客户端。
  4. **登录态复用边界**：Cookie 透传并不自动等价于服务端 Session 共享；JWT/共享 Redis/SSO 可直接复用，测试环境单机内存 Session 无法凭空跨越到本机 JVM（见第 7.4 节）。

---

## 2. 推荐总体架构

推荐将本地 Java 业务服务端口调整为 `8080`，由本地透明代理统一监听 `127.0.0.1:80` 并按 URL 前缀分流：

```mermaid
flowchart TB
    A["浏览器<br/>http://test.example.com"] --> B["hosts 解析<br/>127.0.0.1"]
    B --> C["本地 HTTP 透明代理<br/>127.0.0.1:80 (Python 3 / Java 8)"]
    C --> D{"Host 路由匹配 &<br/>请求路径是否严格匹配 /_web_argm/？"}
    D -->|是| E["剥离前缀 /_web_argm<br/>保留查询参数 / 方法 / Cookie / 请求体"]
    E --> F["本地 Java 服务<br/>127.0.0.1:8080"]
    D -->|否| G["保持原路径与 Host: test.example.com"]
    G --> H["测试环境真实 IP<br/>10.10.10.20:80"]
```

### 流量分流规则示例

| 原始请求路径 | 匹配结果 | 转发目标 | 转发路径 | Host 头 |
|---|---|---|---|---|
| `/_web_argm/api/user?id=100` | 命中 `/_web_argm/` | `127.0.0.1:8080` | `/api/user?id=100` | `127.0.0.1:8080`（可配置） |
| `/_web_argm/` | 命中 `/_web_argm/` | `127.0.0.1:8080` | `/` | `127.0.0.1:8080` |
| `/_web_argm` | 命中 `/_web_argm/` | `127.0.0.1:8080` | `/` | `127.0.0.1:8080` |
| `/_web_argm_test/api/user` | **未命中**（严格段边界） | `10.10.10.20:80` | `/_web_argm_test/api/user` | `test.example.com` |
| `/login` | 未命中 | `10.10.10.20:80` | `/login` | `test.example.com` |
| `/api/common/config` | 未命中 | `10.10.10.20:80` | `/api/common/config` | `test.example.com` |
| `/static/app.js` | 未命中 | `10.10.10.20:80` | `/static/app.js` | `test.example.com` |

---

## 3. Python 3 实现方案

- **定位**：轻量级标准库实现，适合本机或已具备 Python 3.6+ 环境的 Linux 服务器快速运行与调试。
- **核心组件**：
  - `BoundedPooledHTTPServer`：继承 `http.server.HTTPServer`（兼容 Python 3.6+，不依赖 3.7 才引入的 `ThreadingHTTPServer`），绑定有界 `ThreadPoolExecutor` 与 `BoundedSemaphore(worker_threads + max_pending_requests)`，队列满时立即返回 `503 Service Unavailable`，避免无界建线程导致 OOM。
  - `ProxyRequestHandler`：声明 `protocol_version = "HTTP/1.1"`，使用 `send_response_only` 避免注入冗余头，使用 `http.client.HTTPConnection(..., skip_host=True, skip_accept_encoding=True)` 精确控制 `Host` 与请求头；使用 `resp.read1(65536)` 实现分块与大文件的低内存实时流式透传。
  - **严格规则与校验**：解析原始 request-target（保留原始百分号编码）、防 `..` 路径穿越（含 URL 解码检查）、逐条保留多个 `Set-Cookie`、剥离本地 `Set-Cookie` 中的 `Domain=127.0.0.1/localhost`、改写指向内网 IP 的重定向 `Location`。

---

## 4. Java 8 实现方案

- **定位**：严格兼容 JDK 8（已通过 `javac --release 8` 编译验证），零第三方 JAR，适合只有 JDK 8 运行时的生产/测试联调环境。
- **核心组件**：
  - `Main`：在任何网络类加载前通过 `static` 块及 `main` 首行设置 `System.setProperty("sun.net.http.allowRestrictedHeaders", "true")`，支持 `--config` 参数及优雅停机钩子（`Runtime.addShutdownHook`）。
  - `ProxyServer`：基于 `com.sun.net.httpserver.HttpServer` + 有界 `ThreadPoolExecutor`（`ArrayBlockingQueue` + 饱和拒绝策略）。
  - **双后端客户端策略（`upstream.client=auto|socket|urlconnection`）**：
    - `HttpUrlConnectionUpstreamClient`：满足项目“优先考虑 `HttpURLConnection`”的要求，配置 `Proxy.NO_PROXY`、`setInstanceFollowRedirects(false)`、`setFixedLengthStreamingMode` / `setChunkedStreamingMode(8192)`，并通过 `getHeaderFieldKey(i)`/`getHeaderField(i)` 遍历保留多条 `Set-Cookie`。
    - `SocketUpstreamClient`：纯 JDK 8 `java.net.Socket` HTTP/1.1 客户端，在 `auto` 模式下自动接管 `HttpURLConnection` 不支持的 `PATCH` 及带请求体的 `DELETE`/`OPTIONS`/`GET`/`HEAD`，也可通过 `upstream.client=socket` 全量启用，彻底规避 JDK 限制并实现零额外头注入。

---

## 5. 两套方案的核心代码与目录结构

```text
local-http-debug-proxy/
├── README.md                                      # 项目总文档（按 12 节交付规范编写）
├── .gitignore
├── docs/
│   ├── ARCHITECTURE_AND_DESIGN.md                 # 第 8 节 16 个评审问题深度解答与设计说明
│   └── DEPLOYMENT.md                              # Linux 部署、hosts、80 端口权限与排障指南
├── python-proxy/
│   ├── proxy.py                                   # Python 3 完整代理源码（单文件零依赖）
│   ├── config.json                                # 默认单域名单前缀配置
│   ├── config.multi-route.example.json            # 多域名多前缀配置示例
│   ├── start.sh / stop.sh / status.sh             # PID 启停与状态检查脚本
├── java-proxy/
│   ├── src/com/debugproxy/
│   │   ├── Main.java                              # 启动入口、RestrictedHeaders 与 ShutdownHook
│   │   ├── ProxyConfig.java                       # UTF-8 .properties 解析、IP/防环启动校验
│   │   ├── RouteMatcher.java                      # Host 路由、段边界前缀匹配、路径重写、防穿越
│   │   ├── HeaderFilter.java                      # Hop-by-hop 过滤、Framing 校验、Loop/Location/Cookie
│   │   ├── ProxyLogger.java                       # 线程安全日志与敏感凭据/参数脱敏
│   │   ├── UpstreamClient.java                    # 上游转发统一抽象接口
│   │   ├── HttpUrlConnectionUpstreamClient.java   # JDK 8 HttpURLConnection 实现
│   │   ├── SocketUpstreamClient.java              # 纯 Socket HTTP/1.1 流式实现
│   │   └── ProxyServer.java                       # HttpServer + 有界线程池 + 流式响应透传
│   ├── proxy.properties                           # 默认单域名单前缀配置
│   ├── proxy.multi-route.example.properties       # 多域名多前缀配置示例
│   ├── start.sh / stop.sh / status.sh             # 自动 javac 编译与 PID 启停管理脚本
└── tests/
    ├── test_proxy_suite.py                        # 双版本一致性、协议边界与安全自动化测试套件
    ├── test_lifecycle_scripts.sh                  # start/stop/status 生命周期脚本测试
    └── run_all_tests.sh                           # 一键全量验收脚本
```

---

## 6. HTTP 协议兼容性分析

### 6.1 已完整支持的 HTTP 特性

- **HTTP 方法**：`GET`、`POST`、`PUT`、`PATCH`、`DELETE`（含带/不带请求体）、`OPTIONS`（含 CORS 预检）、`HEAD`（仅返回响应头，零响应体）。
- **请求/响应体透传**：原始内容逐字节透传，不改写 JSON/二进制编码；支持大文件 64 KiB 分片流式转发，避免全量加载内存；同时校验并限制 `max_body_bytes`（超限返回 `413 Payload Too Large`）。
- **分块传输（Chunked）**：支持客户端发送 `Transfer-Encoding: chunked` 请求体，并支持透传上游的分块或未知长度响应体，正确处理 `Content-Length` 与 `Transfer-Encoding` 互斥关系（请求同时携带两者直接返回 `400 Bad Request`）。
- **Hop-by-hop 请求/响应头隔离**：严格过滤 `Connection`、`Keep-Alive`、`Proxy-Authenticate`、`Proxy-Authorization`、`TE`、`Trailers`、`Transfer-Encoding`、`Upgrade`、`Proxy-Connection` 以及所有在 `Connection` 头中动态声明的自定义头字段；请求与后端默认采用短连接（`Connection: close`）避免陈旧连接复用污染。
- **重定向（301/302/303/307/308）**：禁用自动跟随，原样返回状态码给浏览器；若开启 `rewrite_location`，仅当 `Location` 指向本路由配置的内网 IP（`upstream_base` 或 `local_base`）时将其重写为浏览器当前访问的 `Host`，保留路径与查询参数；相对路径（如 `/login`）与第三方域名保持原样。
- **多 `Set-Cookie` 与本地 Cookie Domain 修正**：Python 使用 `resp.headers.items()`、Java 使用 `getHeaderFieldKey(i)` + `Headers.add()`，保证多个 `Set-Cookie` 独立行发送而不被逗号合并；本地服务若意外返回 `Domain=127.0.0.1` 或 `localhost`，自动剥离该 `Domain` 属性使其回退为当前测试域名的 Host-only Cookie。

### 6.2 明确暂不支持的 HTTP 特性（Known Limitations）

为保证定位清晰、代码零依赖且可控，以下特性在本工具中**明确不支持**：

| 特性 | 当前行为 | 原因与建议 |
|---|---|---|
| **WebSocket (`Upgrade: websocket`)** | 返回 `501 Not Implemented` | 当前架构为短连接请求/响应模型，不长期占用双向全双工通道 |
| **HTTP CONNECT 隧道与 HTTPS/TLS 终止** | Python 返回 `405 Method Not Allowed`；Java 对 `CONNECT host:port` 权威形式由 `HttpServer` 连接层直接断开拒绝，对 origin-form 返回 `405`；`https://` 绝对 URI 返回 `400` | 需求限定为 HTTP 协议；HTTPS 需在外部前置自签名/测试证书反向代理 |
| **SSE / 无限流长连接推送** | 受限于 `request_timeout_seconds` 超时与短连接策略，超时即断开（`504`） | 如需测试 SSE，建议针对具体接口调大超时或单独旁路 |
| **HTTP/2（h2/h2c）与 HTTP/3** | 监听端与回源端均为 HTTP/1.1 | JDK 8 `HttpServer` 及 Python 标准库原生仅提供 HTTP/1.x |
| **HTTP Request Trailers** | 解析分块结束符时安全消费丢弃 | 大多数业务 HTTP API 不使用尾部元数据 |

---

## 7. 安全性分析

1. **最小暴露面（默认仅监听 `127.0.0.1`）**：默认配置绑定 `127.0.0.1`，不向局域网或公网暴露。若配置为非回环地址，启动日志将输出显眼的 `[WARN]` 告警提示配置防火墙。
2. **杜绝开放代理与 SSRF 风险**：仅允许转发到配置文件静态声明的 `local_base` 和 `upstream_base`（仅限 `http://`，禁止内嵌凭据）。即使收到 `GET http://evil.example/path` 绝对 URI 形式请求，也只取路径并在检验 `Host` 后严格按静态路由转发，绝不根据客户端 URI 发起任意外联。
3. **防代理循环双重机制**：
   - **静态启动校验**：默认禁止 `upstream_base` 使用域名（防止 `/etc/hosts` 生效后引发自身回环），并校验所有目标地址是否指向代理自身监听地址与端口。
   - **运行时跳数检测**：每次转发追加 `X-Debug-Proxy-Loop` 实例标记，检测重复实例 ID 或跳数达到 `max_proxy_hops` 时直接返回 `508 Loop Detected`。
4. **防路径穿越（Path Traversal）**：校验路径分段（同时检查原始分段与百分号解码分段）是否包含 `..`，若存在直接返回 `400 Bad Request`，防止 `/_web_argm/../login` 绕过前缀边界。
5. **敏感信息日志脱敏与防注入**：
   - 严禁记录 `Cookie`、`Set-Cookie`、`Authorization`、`Proxy-Authorization`、请求体及响应体；
   - 自动对 URL 查询参数中的 `token`、`access_token`、`refresh_token`、`password`、`pwd`、`secret`、`session`、`jsessionid`、`jwt`、`api_key` 等敏感键的值脱敏为 `***`；
   - 替换所有日志字段中的 `\r` 和 `\n`，防止 CRLF 日志注入。
6. **Cookie 与登录态复用前提与限制**：
   - 浏览器仍访问原测试域名，因此所有浏览器 Cookie（含 `HttpOnly`）均会随 `/_web_argm/...` 请求由代理原样透传给本地 Java 服务；
   - **无状态 Token（JWT / 签名 Cookie）**：本地 Java 服务只要配置相同的验签密钥或公钥即可直接复用登录态；
   - **共享会话存储（Redis / 统一认证中心）**：本地 Java 服务需打通网络并配置指向测试环境相同的 Redis / Auth 中心；
   - **测试环境单机 JVM 内存 Session**：Cookie 透传本身**无法**让本机进程自动读取测试环境服务器内存中的 Session 对象，此类场景需将测试环境改造为共享 Session 或测试期间使用独立 Token。

---

## 8. 配置文件设计

### 8.1 单域名基础配置

- Python：[python-proxy/config.json](python-proxy/config.json)
- Java 8：[java-proxy/proxy.properties](java-proxy/proxy.properties)

支持需求文档 6.2 节定义的所有核心字段（`listen_host`/`listen.host`、`listen_port`/`listen.port`、`prefix`、`local_base`/`local.base`、`upstream_base`/`upstream.base`、`upstream_host_header`/`upstream.host`、超时与请求体大小限制），并补充了 `strict_host_check`、`rewrite_location`、`rewrite_local_cookie_domain`、`worker_threads`、`max_pending_requests` 等工程开关。

### 8.2 多域名与多前缀扩展配置

当需要同时联调多个测试域名或在同一域名下将不同前缀转发至多个本地微服务端口时，可参考：

- Python：[python-proxy/config.multi-route.example.json](python-proxy/config.multi-route.example.json)
- Java 8：[java-proxy/proxy.multi-route.example.properties](java-proxy/proxy.multi-route.example.properties)

规则按**规范化前缀长度降序**匹配（最长前缀优先），例如 `/_web_argm/v2/` 优先于 `/_web_argm/` 命中；多路由配置默认开启 `strict_host_check=true`，对未知 `Host` 返回 `421 Misdirected Request`。

---

## 9. 启动、停止和状态管理设计

两套方案均提供标准化进程管理脚本，互不干扰，通过 `run/proxy.pid` 与 `logs/proxy.log` 管理后台进程：

- **`start.sh [配置文件路径]`**：
  - 校验运行环境（Java 版本还会检查源文件修改时间并按需自动执行 `javac -encoding UTF-8` 编译到 `build/`）；
  - 防重复启动与僵尸 PID 清理（结合 `kill -0` 与 `ps -o args=` 核验进程身份）；
  - 使用 `nohup` 后台启动，轮询监听端口就绪状态（最长 3s）；若因 80 端口权限不足或配置报错立刻退出，会自动清理 PID 文件、打印最近错误日志并给出提权提示。
- **`stop.sh`**：发送 `SIGTERM` 触发优雅停机并等待最多 10 秒，超时才兜底 `SIGKILL`，清理 PID 文件。
- **`status.sh`**：检测真实进程存活状态，输出 `RUNNING`/`STOPPED`、PID、运行时长（`etime`）、监听地址、当前配置文件与日志路径（运行中返回 `0`，已停止返回 `3`）。

---

## 10. 测试方案

项目提供完整的零依赖自动化验收测试套件（基于 Python 3 `unittest` 与 Bash）：

- **JDK 8 严格 API 兼容性检查**：`javac --release 8 -encoding UTF-8` 全量编译检查，确保未使用任何 JDK 9+ API。
- **端到端三目标一致性套件**（[tests/test_proxy_suite.py](tests/test_proxy_suite.py)）：使用本地 mock 上游与 mock 本地服务（均运行在临时随机端口，不修改系统 `/etc/hosts`、不绑定 80 端口），对以下三个运行形态运行完全相同的 20+ 项测试用例：
  1. Python 3 代理
  2. Java 8 代理（默认 `auto` 模式：`HttpURLConnection` + `Socket` 回退）
  3. Java 8 代理（纯 `socket` 模式：`SocketUpstreamClient`）
- **生命周期脚本测试**（[tests/test_lifecycle_scripts.sh](tests/test_lifecycle_scripts.sh)）：覆盖双版本的 `start.sh` -> `status.sh` -> 真实 HTTP 转发 -> 重复启动保护 -> `stop.sh` -> `status.sh`。

一键执行全部测试：

```bash
./tests/run_all_tests.sh
```

---

## 11. Python 与 Java 8 方案对比

| 对比维度 | Python 3 标准库方案 | Java 8 原生 API 方案 |
|---|---|---|
| **环境先决条件** | 需系统已安装 Python 3.6+（题目中尚未确认） | **仅需已确认必装的 JDK 8** |
| **依赖安装** | 零第三方库（纯标准库） | 零第三方 JAR（纯 JDK 8 API） |
| **部署与变更速度** | 单文件脚本，改完即运行，无需编译 | `start.sh` 自动按需 `javac` 编译，几乎无感知 |
| **协议可控性** | `http.client` 可直接透传 `PATCH`、`Host` 与所有方法 | `HttpURLConnection` 对 `Host` 和 `PATCH` 有历史约束，本项目通过 `allowRestrictedHeaders` + `SocketUpstreamClient` 补齐 |
| **并发与内存开销** | 受限于 GIL（I/O 密集下影响有限），内存占用极低（~20MB） | 真多线程线程池，吞吐更强，JVM 常驻内存略高（~60-120MB） |
| **错误排查与可维护性** | 代码紧凑（单个 `proxy.py`），阅读直观 | 模块拆分清晰，强类型编译期检查 |

---

## 12. 推荐最终采用的方案与扩展建议

### 12.1 推荐采用方案

- **生产/团队通用默认推荐：Java 8 版本（`java-proxy`）**
  - 理由：需求运行环境已明确必然具备 JDK 8，而 Python 是否存在尚未确认；Java 8 版本零外部依赖、`start.sh` 自动编译、真多线程并发稳定，且通过双引擎（`HttpURLConnection` + `SocketUpstreamClient`）彻底解决了 JDK 历史 HTTP 客户端缺陷。
- **快速个人调试/已预装 Python 3 环境推荐：Python 3 版本（`python-proxy`）**
  - 理由：单文件源码无编译步骤、启动瞬时完成、进程占用内存极小，两版本配置文件语义与协议行为 100% 对等，可随时无缝切换。

### 12.2 后续扩展建议

1. **多实例/热加载**：若后续需要频繁修改路由规则而不中断长请求，可增加 `SIGHUP` 或管理接口触发配置热加载。
2. **HTTPS 测试环境适配**：若测试环境后续升级为 HTTPS，可在不修改现有 Java/Python 代理核心的基础上，在最前端通过内网安全机器部署轻量 TLS 终止层，或使用 Java `HttpsServer` 加载本地开发自签证书。
3. **规则按 HTTP Method 细分**：当前按路径前缀分流已满足大多数 REST API 联调；后续可在 `LocalRule` 中增加 `methods` 过滤字段，实现诸如“仅将 `POST /_web_argm/api/order` 转发到本地”的更细粒度路由。

更多设计问答与部署细节请查阅：
- [架构评审与 16 个核心问题深度解答](docs/ARCHITECTURE_AND_DESIGN.md)
- [Linux 环境部署、hosts、80 端口权限与排障指南](docs/DEPLOYMENT.md)
