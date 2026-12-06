# Linux 部署、配置与排障指南

本文档说明如何在真实 Linux 联调环境中安全部署本工具，重点覆盖 **DNS 真实 IP 获取**、**`/etc/hosts` 配置**、**80 端口绑定策略** 及 **常见故障排查**。

---

## 一、部署前准备：获取测试环境真实 IP（关键步骤）

**切记：必须在修改 `/etc/hosts` 之前查询测试环境域名的真实 IP！**

```bash
# 方式 1：使用 getent（通用）
getent hosts test.example.com

# 方式 2：使用 dig 或 nslookup
dig +short test.example.com
nslookup test.example.com
```

假设查询到的真实 IP 为 `10.10.10.20`，请将该 IP 写入代理配置文件的 `upstream_base` / `upstream.base` 中：

- Python ([python-proxy/config.json](../python-proxy/config.json))：
  ```json
  "upstream_base": "http://10.10.10.20:80",
  "upstream_host_header": "test.example.com"
  ```
- Java 8 ([java-proxy/proxy.properties](../java-proxy/proxy.properties))：
  ```properties
  upstream.base=http://10.10.10.20:80
  upstream.host=test.example.com
  ```

---

## 二、调整本地 Java 业务服务端口

如果本地待调试的 Java 服务原本也监听 `80` 端口，由于代理需要占用 `80` 端口接收浏览器流量，请将本地 Java 服务的端口调整为 `8080`（仅需修改启动参数或本地配置文件，**无需修改业务代码**）：

```bash
# 示例：启动本地 Java 业务服务在 127.0.0.1:8080
java -Dserver.port=8080 -jar your-service.jar
```

---

## 三、Linux 80 端口绑定方案（四选一）

Linux 默认不允许非 root 普通用户绑定 1024 以下特权端口（如 `80`）。可根据服务器权限选择以下任意一种方案：

### 方案 A：使用 `sudo` 启停代理（最简单）

```bash
sudo ./java-proxy/start.sh
# 或
sudo ./python-proxy/start.sh
```

### 方案 B：授予 `CAP_NET_BIND_SERVICE` 能力（无需全程 root）

> 注意：若使用 JDK 8，需注意部分发行版 `java` 使用动态库 `libjli.so`，授予 capability 时若遇到动态链接限制更推荐方案 C。

```bash
# 对 Python 3 解释器授权（注意会影响同一解释器的所有进程）
sudo setcap 'cap_net_bind_service=+ep' "$(readlink -f "$(command -v python3)")"
```

### 方案 C：代理监听 `8088`，通过本机 `iptables` 将 `80` 重定向到 `8088`（推荐无 root 启动进程方案）

将代理配置改为 `listen.host=127.0.0.1`、`listen.port=8088`，普通用户直接启动代理后，用一次 `iptables` 规则完成端口映射：

```bash
# 本机浏览器访问 127.0.0.1:80 时重定向到 8088
sudo iptables -t nat -A OUTPUT -o lo -p tcp --dport 80 -j REDIRECT --to-ports 8088

# 若浏览器在另一台机器访问本机网卡 IP:80（且代理监听在对应网卡 IP:8088）
# sudo iptables -t nat -A PREROUTING -p tcp --dport 80 -j REDIRECT --to-ports 8088

# 取消转发规则：
# sudo iptables -t nat -D OUTPUT -o lo -p tcp --dport 80 -j REDIRECT --to-ports 8088
```

### 方案 D：代理监听非特权端口（如 `8088`）

若无法获得任何 root / `iptables` 权限，可直接配置 `listen.port=8088`，浏览器访问 `http://test.example.com:8088`（注意：若测试页面内嵌写死了不带端口的跳转链接，仍建议使用方案 A 或方案 C）。

---

## 四、配置 `/etc/hosts`

### 场景 1：浏览器与代理在同一台 Linux 机器

编辑 `/etc/hosts`：

```text
127.0.0.1 test.example.com
```

### 场景 2：浏览器运行在开发机（如 Windows/macOS），代理运行在另一台 Linux 开发机（如 `192.168.1.50`）

1. 在 Linux 代理配置中将 `listen_host` / `listen.host` 修改为该机器局域网可达 IP（如 `192.168.1.50`，不要轻易设为 `0.0.0.0`，并在防火墙限制仅允许开发机 IP 访问）；
2. 在**浏览器所在机器**的 hosts 文件中添加：
   ```text
   192.168.1.50 test.example.com
   ```

---

## 五、启停与日常切换联调

### 启动代理（进入联调模式）

```bash
# Java 8 版本（自动编译后后台启动）
./java-proxy/start.sh

# 或 Python 3 版本
./python-proxy/start.sh
```

### 查看运行状态与实时日志

```bash
./java-proxy/status.sh
tail -f ./java-proxy/logs/proxy.log
```

### 停止代理（快速切回直连或配合注释 hosts 恢复常规环境）

```bash
./java-proxy/stop.sh
```

### 修改配置后重启

```bash
./java-proxy/stop.sh && ./java-proxy/start.sh
```

---

## 六、常见错误码与排障指南

| 现象 / 返回状态码 | 原因定位 | 处理方式 |
|---|---|---|
| 启动报 `Permission denied` / `Failed to bind` | 非 root 绑定 80 端口或 80 端口已被 Nginx/Apache 占用 | 用 `ss -lntp \| grep :80` 检查端口占用；按第三节选择 `sudo` 或 `iptables` 方案 |
| 启动报 `uses a hostname instead of an IP literal` | `upstream_base` 填了域名而非真实 IP，被防死循环机制拦截 | 先执行 `getent hosts <域名>` 查真实 IP 后填入 `upstream_base` |
| 启动报 `Self-loop detected` | 目标地址指向了代理自身的监听端口 | 检查 `local_base`（应为 `8080`）与 `listen_port`（应为 `80`）是否冲突 |
| **502 Bad Gateway** | 本地 Java 服务（`8080`）未启动，或测试环境真实 IP 不可达 | 确认本地服务已运行在 `8080`；用 `curl -i -H "Host: test.example.com" http://10.10.10.20/` 验证测试环境连通性 |
| **504 Gateway Timeout** | 本地断点调试停留过久或测试环境响应超过 `timeout` | 调大 `request_timeout_seconds` / `timeout.seconds`（如调试断点可设为 `300`） |
| **508 Loop Detected** | 存在多级转发环路（请求经过了自身实例或跳数超限） | 检查 `upstream_base` 是否误指回了本机代理端口，或清理多余的代理跳转 |
| **421 Misdirected Request** | 多域名模式下开启了 `strict_host_check=true`，但请求头 `Host` 未匹配任何路由 | 在配置 `routes` 中补全该域名，或检查浏览器访问的 Host |
| **413 Payload Too Large** | 上传文件或请求体超过 `max_body_bytes`（默认 10 MiB） | 按需调大 `max_body_bytes` / `max.body.bytes`（设为 `0` 表示不限制） |
| **501 Not Implemented** | 浏览器发起了 `Upgrade: websocket` 请求 | 本工具定位为 HTTP 请求透明代理，暂不支持 WebSocket 长连接 |
| **401 / 登录跳转循环** | 本地服务未同步测试环境登录校验秘钥或内存 Session | 参考 [README.md](../README.md) 第 7.6 节与 [ARCHITECTURE_AND_DESIGN.md](ARCHITECTURE_AND_DESIGN.md) 第二节对齐认证方案 |
