package com.debugproxy;

import java.io.IOException;
import java.net.BindException;

/**
 * CLI entrypoint for the JDK 8 Linux Local HTTP Transparent Debug Proxy.
 */
public final class Main {

    static {
        // Must be set before java.net.HttpURLConnection initializes its static restricted headers set.
        System.setProperty("sun.net.http.allowRestrictedHeaders", "true");
    }

    private Main() {
    }

    public static void main(String[] args) {
        System.setProperty("sun.net.http.allowRestrictedHeaders", "true");

        String configPath = "proxy.properties";
        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            if ("--config".equals(arg) || "-c".equals(arg)) {
                if (i + 1 >= args.length) {
                    System.err.println("[CONFIG ERROR] Missing path argument after " + arg);
                    System.exit(2);
                    return;
                }
                configPath = args[++i];
            } else if ("--help".equals(arg) || "-h".equals(arg)) {
                System.out.println("Usage: java -Dsun.net.http.allowRestrictedHeaders=true com.debugproxy.Main [--config <path>]");
                return;
            } else {
                System.err.println("[CONFIG ERROR] Unknown argument: " + arg);
                System.exit(2);
                return;
            }
        }

        ProxyConfig config;
        try {
            config = ProxyConfig.loadFromFile(configPath);
        } catch (ProxyConfig.ConfigException e) {
            System.err.println("[CONFIG ERROR] " + e.getMessage());
            System.exit(2);
            return;
        }

        final ProxyLogger logger;
        try {
            logger = new ProxyLogger(config.getLogFile());
        } catch (IOException e) {
            System.err.println("[LOGGER ERROR] " + e.getMessage());
            System.exit(1);
            return;
        }

        if (!ProxyConfig.isLoopbackHost(config.getListenHost())) {
            logger.warn("listen.host is '" + config.getListenHost()
                    + "' (non-loopback). Ensure firewall rules restrict access to prevent unintended network exposure.");
        }

        final ProxyServer server;
        try {
            server = new ProxyServer(config, logger);
        } catch (BindException e) {
            logger.error("Failed to bind " + config.getListenHost() + ":" + config.getListenPort()
                    + ": " + e.getMessage()
                    + ". If binding port 80, run with sudo, CAP_NET_BIND_SERVICE, iptables redirect, or use a port >= 1024.");
            logger.close();
            System.exit(1);
            return;
        } catch (IOException e) {
            logger.error("Failed to start proxy server on " + config.getListenHost()
                    + ":" + config.getListenPort() + ": " + e.getMessage());
            logger.close();
            System.exit(1);
            return;
        }

        Runtime.getRuntime().addShutdownHook(new Thread(new Runnable() {
            @Override
            public void run() {
                server.stopGracefully(5);
                logger.close();
            }
        }, "proxy-shutdown-hook"));

        server.start();

        logger.info("Java 8 HTTP debug proxy listening on http://"
                + config.getListenHost() + ":" + config.getListenPort()
                + " (routes=" + config.getRoutes().size()
                + ", strict_host=" + config.isStrictHostCheck()
                + ", upstream_client=" + config.getUpstreamClientMode() + ")");

        for (ProxyConfig.RouteConfig route : config.getRoutes()) {
            StringBuilder rulesDesc = new StringBuilder();
            for (int i = 0; i < route.getLocalRules().size(); i++) {
                ProxyConfig.LocalRule r = route.getLocalRules().get(i);
                if (i > 0) {
                    rulesDesc.append(", ");
                }
                rulesDesc.append(r.getRawPrefix()).append("->").append(r.getLocalBase().getOrigin());
            }
            logger.info("Route host=" + route.getHost()
                    + " upstream=" + route.getUpstreamBase().getOrigin()
                    + " (Host=" + route.getUpstreamHostHeader() + ")"
                    + " local_rules=[" + rulesDesc.toString() + "]");
        }
    }
}
