package xzy.fz.handler;

import xzy.fz.monitor.Monitor;

import io.netty.bootstrap.Bootstrap;
import io.netty.handler.timeout.IdleState;
import io.netty.handler.timeout.IdleStateEvent;
import io.netty.handler.timeout.IdleStateHandler;
import io.netty.channel.*;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.handler.codec.http.HttpClientCodec;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.socksx.SocksPortUnificationServerHandler;
import io.netty.handler.codec.socksx.v4.*;
import io.netty.handler.codec.socksx.v5.*;
import io.netty.handler.ssl.SslContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import xzy.fz.config.Config;
import xzy.fz.config.ConfigLoader;
import xzy.fz.handler.upstream.DirectTunnelHandler;
import xzy.fz.handler.upstream.Socks4ConnectHandler;
import xzy.fz.handler.upstream.Socks5ConnectHandler;
import xzy.fz.log.AccessLog;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

/**
 * Netty handler for SOCKS4 and SOCKS5 proxy protocols.
 * <p>
 * This handler implements both SOCKS4 (RFC 1928) and SOCKS5 protocols,
 * forwarding connections to the upstream HTTPS proxy using HTTP CONNECT.
 * <p>
 * The {@link SocksPortUnificationServerHandler} in the pipeline automatically
 * detects the SOCKS version and routes to appropriate decoders.
 *
 * <h2>SOCKS4 vs SOCKS5:</h2>
 * <pre>
 * Client                    nio-tunnel                 Upstream HTTPS Proxy
 *   |                           |                              |
 *   |-- Initial (auth methods)->|                              |
 *   |<-- Auth method response --|                              |
 *   |                           |                              |
 *   |-- [Password auth] ------->| (optional)                   |
 *   |<-- [Auth response] -------|                              |
 *   |                           |                              |
 *   |-- CONNECT host:port ----->|                              |
 *   |                           |-- TLS + CONNECT host:port -->|
 *   |                           |<-- 200 Connection OK --------|
 *   |<-- Success response ------|                              |
 *   |                           |                              |
 *   |<=========== Bidirectional raw byte relay ===============>|
 * </pre>
 * <table border="1">
 *   <tr><th>Feature</th><th>SOCKS4</th><th>SOCKS5</th></tr>
 *   <tr><td>Authentication</td><td>Userid only</td><td>Username/Password, GSSAPI</td></tr>
 *   <tr><td>IPv6</td><td>No</td><td>Yes</td></tr>
 *   <tr><td>Domain names</td><td>SOCKS4a only</td><td>Yes</td></tr>
 *   <tr><td>UDP</td><td>No</td><td>Yes</td></tr>
 * </table>
 *
 * <h2>Supported Commands:</h2>
 * <ul>
 *   <li><b>CONNECT</b> - TCP connection to target (supported)</li>
 *   <li><b>BIND</b> - Not supported</li>
 *   <li><b>UDP ASSOCIATE</b> - Not supported (SOCKS5 only)</li>
 * </ul>
 */
public class Socks5Handler extends ChannelInboundHandlerAdapter {
    private static final Logger log = LoggerFactory.getLogger(Socks5Handler.class);

    private final Config config;
    private final SslContext sslContext;
    private final AccessLog accessLog;

    /**
     * Creates a new SOCKS5 handler.
     *
     * @param config     Proxy configuration
     * @param sslContext SSL context for upstream TLS connections
     * @param accessLog  Access log instance (may be null)
     */
    public Socks5Handler(Config config, SslContext sslContext, AccessLog accessLog) {
        this.config = config;
        this.sslContext = sslContext;
        this.accessLog = accessLog;
    }

    /**
     * Handles incoming SOCKS4 and SOCKS5 messages.
     * Routes to appropriate handler based on message type.
     */
    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) {
        // SOCKS4 messages
        if (msg instanceof Socks4CommandRequest request) {
            handleSocks4Command(ctx, request);
        }
        // SOCKS5 messages
        else if (msg instanceof Socks5InitialRequest request) {
            handleInitialRequest(ctx, request);
        } else if (msg instanceof Socks5PasswordAuthRequest request) {
            handlePasswordAuth(ctx, request);
        } else if (msg instanceof Socks5CommandRequest request) {
            handleCommandRequest(ctx, request);
        } else {
            ctx.fireChannelRead(msg);
        }
    }

    // ==================== SOCKS4 Handlers ====================

    /**
     * Handles SOCKS4/SOCKS4a CONNECT command.
     * If the target matches a no-proxy pattern, connects directly; otherwise via upstream.
     */
    private void handleSocks4Command(ChannelHandlerContext ctx, Socks4CommandRequest request) {
        // SOCKS4/4a USERID cannot satisfy the required username/password authentication.
        if (config.requireClientAuth()) {
            log.info("Rejecting SOCKS4/4a from {}: local authentication requires SOCKS5",
                    ctx.channel().remoteAddress());
            ctx.writeAndFlush(new DefaultSocks4CommandResponse(Socks4CommandStatus.REJECTED_OR_FAILED))
                    .addListener(ChannelFutureListener.CLOSE);
            return;
        }

        // Only CONNECT command is supported
        if (request.type() != Socks4CommandType.CONNECT) {
            log.warn("Unsupported SOCKS4 command: {}", request.type());
            ctx.writeAndFlush(new DefaultSocks4CommandResponse(Socks4CommandStatus.REJECTED_OR_FAILED))
                    .addListener(ChannelFutureListener.CLOSE);
            return;
        }

        String targetHost = request.dstAddr();
        int targetPort = request.dstPort();

        // Capture start time and client address for access logging
        long startTime = System.currentTimeMillis();
        String clientAddress = extractClientAddress(ctx);

        if (config.noProxyMatcher().matches(targetHost)) {
            log.info("SOCKS4 CONNECT {}:{} DIRECT (no-proxy, userid: {})",
                    targetHost, targetPort, request.userId());
            connectSocks4Direct(ctx, targetHost, targetPort, startTime, clientAddress);
        } else {
            log.info("SOCKS4 CONNECT {}:{} via upstream {}:{} (userid: {})",
                    targetHost, targetPort, config.upstreamHost(), config.upstreamPort(), request.userId());
            connectSocks4ViaUpstream(ctx, targetHost, targetPort, startTime, clientAddress);
        }
    }

    /**
     * Connects directly to the target for SOCKS4 CONNECT (bypasses upstream proxy).
     */
    private void connectSocks4Direct(ChannelHandlerContext ctx, String targetHost, int targetPort,
                                      long startTime, String clientAddress) {
        var flow = Monitor.begin(ctx, targetHost, targetPort, "socks4", true, config);
        Bootstrap bootstrap = new Bootstrap();
        bootstrap.group(ctx.channel().eventLoop())
                .channel(NioSocketChannel.class)
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, config.connectTimeoutMillis())
                .option(ChannelOption.TCP_NODELAY, true)
                .handler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(SocketChannel ch) {
                        Monitor.attach(ch, flow);
                        ch.pipeline().addLast(new DirectTunnelHandler(
                                ctx,
                                () -> ctx.writeAndFlush(
                                        new DefaultSocks4CommandResponse(Socks4CommandStatus.SUCCESS)),
                                () -> ctx.writeAndFlush(new DefaultSocks4CommandResponse(
                                        Socks4CommandStatus.REJECTED_OR_FAILED))
                                        .addListener(ChannelFutureListener.CLOSE),
                                pipeline -> {
                                    removeHandlerSafely(pipeline, Socks4ServerDecoder.class);
                                    removeHandlerSafely(pipeline, Socks4ServerEncoder.class);
                                    removeHandlerByName(pipeline, "socks-unification");
                                    removeHandlerByName(pipeline, "socks5-handler");
                                },
                                accessLog, startTime, clientAddress, targetHost, targetPort
                        ));
                    }
                });

        trackConnect(ctx, bootstrap.connect(targetHost, targetPort)).addListener((ChannelFutureListener) future -> {
            if (!future.isSuccess()) {
                        Monitor.failed(future.channel(), future.cause());
                log.error("SOCKS4 direct connect to {}:{} failed: {}", targetHost, targetPort,
                        future.cause().getMessage());
                ctx.writeAndFlush(new DefaultSocks4CommandResponse(Socks4CommandStatus.REJECTED_OR_FAILED))
                        .addListener(ChannelFutureListener.CLOSE);
            }
        });
    }

    /**
     * Connects to the target via the upstream proxy for SOCKS4 CONNECT.
     */
    private void connectSocks4ViaUpstream(ChannelHandlerContext ctx, String targetHost, int targetPort,
                                           long startTime, String clientAddress) {
        var flow = Monitor.begin(ctx, targetHost, targetPort, "socks4", false, config);
        Bootstrap bootstrap = new Bootstrap();
        bootstrap.group(ctx.channel().eventLoop())
                .channel(NioSocketChannel.class)
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, config.connectTimeoutMillis())
                .option(ChannelOption.TCP_NODELAY, true)
                .handler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(SocketChannel ch) {
                        Monitor.attach(ch, flow);
                        ChannelPipeline p = ch.pipeline();
                        // Add SSL handler if upstream requires TLS
                        if (sslContext != null) {
                            p.addLast(sslContext.newHandler(ch.alloc(),
                                    config.upstreamHost(), config.upstreamPort()));
                        }
                        // HTTP codec for CONNECT handshake with upstream
                        p.addLast(new HttpClientCodec());
                        p.addLast(new HttpObjectAggregator(65536));
                        // Handler for upstream CONNECT response (SOCKS4 version)
                        p.addLast(new Socks4ConnectHandler(ctx, targetHost, targetPort, config,
                                accessLog, startTime, clientAddress));
                    }
                });

        trackConnect(ctx, bootstrap.connect(config.upstreamHost(), config.upstreamPort()))
                .addListener((ChannelFutureListener) future -> {
                    if (!future.isSuccess()) {
                        Monitor.failed(future.channel(), future.cause());
                        log.error("Failed to connect to upstream for SOCKS4: {}",
                                future.cause().getMessage());
                        ctx.writeAndFlush(new DefaultSocks4CommandResponse(
                                        Socks4CommandStatus.REJECTED_OR_FAILED))
                                .addListener(ChannelFutureListener.CLOSE);
                    }
                });
    }

    // ==================== SOCKS5 Handlers ====================

    /**
     * Handles SOCKS5 initial handshake - authentication method negotiation.
     * <p>
     * The client sends a list of supported authentication methods.
     * We respond with either:
     * <ul>
     *   <li>NO_AUTH (0x00) - if client auth is not required</li>
     *   <li>PASSWORD (0x02) - if client auth is required</li>
     * </ul>
     */
    private void handleInitialRequest(ChannelHandlerContext ctx, Socks5InitialRequest request) {
        log.debug("SOCKS5 initial request from {}: methods={}",
                ctx.channel().remoteAddress(), request.authMethods());

        Socks5AuthMethod selected = config.requireClientAuth() ? Socks5AuthMethod.PASSWORD : Socks5AuthMethod.NO_AUTH;
        if (!request.authMethods().contains(selected)) {
            ctx.writeAndFlush(new DefaultSocks5InitialResponse(Socks5AuthMethod.UNACCEPTED))
                    .addListener(ChannelFutureListener.CLOSE);
            return;
        }
        if (config.requireClientAuth()) {
            // Require username/password authentication (method 0x02)
            // Add decoder for password auth request
            ctx.pipeline().addBefore(ctx.name(), "socks5-password-decoder",
                    new Socks5PasswordAuthRequestDecoder());
            ctx.writeAndFlush(new DefaultSocks5InitialResponse(Socks5AuthMethod.PASSWORD));
        } else {
            // No authentication required (method 0x00)
            // Add decoder for command request
            ctx.pipeline().addBefore(ctx.name(), "socks5-command-decoder",
                    new Socks5CommandRequestDecoder());
            ctx.writeAndFlush(new DefaultSocks5InitialResponse(Socks5AuthMethod.NO_AUTH));
        }
    }

    /**
     * Handles SOCKS5 username/password authentication.
     * <p>
     * Validates credentials against configured listen.username and listen.password.
     * On success, adds the command decoder and sends SUCCESS.
     * On failure, sends FAILURE and closes the connection.
     */
    private void handlePasswordAuth(ChannelHandlerContext ctx, Socks5PasswordAuthRequest request) {
        String expectedAuth = config.expectedClientAuthHeader();
        String providedAuth = ConfigLoader.basicHeader(request.username(), request.password());

        if (providedAuth.equals(expectedAuth)) {
            log.debug("SOCKS5 authentication successful for user: {}", request.username());
            // Add command decoder for next phase
            ctx.pipeline().addBefore(ctx.name(), "socks5-command-decoder",
                    new Socks5CommandRequestDecoder());
            ctx.writeAndFlush(new DefaultSocks5PasswordAuthResponse(Socks5PasswordAuthStatus.SUCCESS));
        } else {
            log.warn("SOCKS5 authentication failed for user: {}", request.username());
            ctx.writeAndFlush(new DefaultSocks5PasswordAuthResponse(Socks5PasswordAuthStatus.FAILURE))
                    .addListener(ChannelFutureListener.CLOSE);
        }
    }

    /**
     * Handles SOCKS5 command requests.
     * Only CONNECT command is supported. Checks no-proxy list before routing.
     */
    private void handleCommandRequest(ChannelHandlerContext ctx, Socks5CommandRequest request) {
        // Only CONNECT command is supported
        if (request.type() != Socks5CommandType.CONNECT) {
            log.warn("Unsupported SOCKS5 command: {}", request.type());
            ctx.writeAndFlush(new DefaultSocks5CommandResponse(
                            Socks5CommandStatus.COMMAND_UNSUPPORTED, Socks5AddressType.IPv4))
                    .addListener(ChannelFutureListener.CLOSE);
            return;
        }

        String targetHost = request.dstAddr();
        int targetPort = request.dstPort();

        // Capture start time and client address for access logging
        long startTime = System.currentTimeMillis();
        String clientAddress = extractClientAddress(ctx);

        if (config.noProxyMatcher().matches(targetHost)) {
            log.info("SOCKS5 CONNECT {}:{} DIRECT (no-proxy)", targetHost, targetPort);
            connectSocks5Direct(ctx, request, targetHost, targetPort, startTime, clientAddress);
        } else {
            log.info("SOCKS5 CONNECT {}:{} via upstream {}:{}",
                    targetHost, targetPort, config.upstreamHost(), config.upstreamPort());
            connectSocks5ViaUpstream(ctx, targetHost, targetPort, startTime, clientAddress);
        }
    }

    /**
     * Connects directly to the target for SOCKS5 CONNECT (bypasses upstream proxy).
     */
    private void connectSocks5Direct(ChannelHandlerContext ctx, Socks5CommandRequest request,
                                      String targetHost, int targetPort,
                                      long startTime, String clientAddress) {
        var flow = Monitor.begin(ctx, targetHost, targetPort, "socks5", true, config);
        Bootstrap bootstrap = new Bootstrap();
        bootstrap.group(ctx.channel().eventLoop())
                .channel(NioSocketChannel.class)
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, config.connectTimeoutMillis())
                .option(ChannelOption.TCP_NODELAY, true)
                .handler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(SocketChannel ch) {
                        Monitor.attach(ch, flow);
                        ch.pipeline().addLast(new DirectTunnelHandler(
                                ctx,
                                () -> ctx.writeAndFlush(Socks5ConnectHandler.boundResponse(
                                        (java.net.InetSocketAddress) ch.localAddress())),
                                () -> ctx.writeAndFlush(new DefaultSocks5CommandResponse(
                                        Socks5CommandStatus.FAILURE, Socks5AddressType.IPv4))
                                        .addListener(ChannelFutureListener.CLOSE),
                                pipeline -> {
                                    removeSocks5Handlers(pipeline);
                                    removeHandlerSafely(pipeline, Socks5Handler.class);
                                },
                                accessLog, startTime, clientAddress, targetHost, targetPort
                        ));
                    }
                });

        trackConnect(ctx, bootstrap.connect(targetHost, targetPort)).addListener((ChannelFutureListener) future -> {
            if (!future.isSuccess()) {
                        Monitor.failed(future.channel(), future.cause());
                log.error("SOCKS5 direct connect to {}:{} failed: {}", targetHost, targetPort,
                        future.cause().getMessage());
                ctx.writeAndFlush(new DefaultSocks5CommandResponse(
                        Socks5CommandStatus.FAILURE, Socks5AddressType.IPv4))
                        .addListener(ChannelFutureListener.CLOSE);
            }
        });
    }

    /**
     * Connects to the target via the upstream proxy for SOCKS5 CONNECT.
     */
    private void connectSocks5ViaUpstream(ChannelHandlerContext ctx, String targetHost, int targetPort,
                                           long startTime, String clientAddress) {
        // Connect to upstream proxy via HTTP CONNECT
        var flow = Monitor.begin(ctx, targetHost, targetPort, "socks5", false, config);
        Bootstrap bootstrap = new Bootstrap();
        bootstrap.group(ctx.channel().eventLoop())
                .channel(NioSocketChannel.class)
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, config.connectTimeoutMillis())
                .option(ChannelOption.TCP_NODELAY, true)
                .handler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(SocketChannel ch) {
                        Monitor.attach(ch, flow);
                        ChannelPipeline p = ch.pipeline();
                        // Add SSL handler if upstream requires TLS
                        if (sslContext != null) {
                            p.addLast(sslContext.newHandler(ch.alloc(),
                                    config.upstreamHost(), config.upstreamPort()));
                        }
                        // HTTP codec for CONNECT handshake with upstream
                        p.addLast(new HttpClientCodec());
                        p.addLast(new HttpObjectAggregator(65536));
                        // Handler for upstream CONNECT response
                        p.addLast(new Socks5ConnectHandler(ctx, targetHost, targetPort, config,
                                accessLog, startTime, clientAddress));
                    }
                });

        trackConnect(ctx, bootstrap.connect(config.upstreamHost(), config.upstreamPort()))
                .addListener((ChannelFutureListener) future -> {
                    if (!future.isSuccess()) {
                        Monitor.failed(future.channel(), future.cause());
                        log.error("Failed to connect to upstream for SOCKS5: {}",
                                future.cause().getMessage());
                        ctx.writeAndFlush(new DefaultSocks5CommandResponse(
                                        Socks5CommandStatus.FAILURE, Socks5AddressType.IPv4))
                                .addListener(ChannelFutureListener.CLOSE);
                    }
                });
    }

    /**
     * Removes all SOCKS5 related handlers from pipeline.
     */
    private void removeSocks5Handlers(ChannelPipeline pipeline) {
        removeHandlerSafely(pipeline, io.netty.handler.codec.socksx.SocksPortUnificationServerHandler.class);
        removeHandlerSafely(pipeline, Socks5CommandRequestDecoder.class);
        removeHandlerSafely(pipeline, Socks5PasswordAuthRequestDecoder.class);
        removeHandlerSafely(pipeline, Socks5InitialRequestDecoder.class);
    }

    private void removeHandlerSafely(ChannelPipeline pipeline,
                                      Class<? extends io.netty.channel.ChannelHandler> handlerType) {
        try {
            pipeline.remove(handlerType);
        } catch (Exception ignored) {
        }
    }

    private void removeHandlerByName(ChannelPipeline pipeline, String name) {
        try {
            pipeline.remove(name);
        } catch (Exception ignored) {
        }
    }

    /**
     * Extracts the client IP address from the channel context.
     */
    private String extractClientAddress(ChannelHandlerContext ctx) {
        try {
            java.net.SocketAddress remoteAddress = ctx.channel().remoteAddress();
            if (remoteAddress instanceof java.net.InetSocketAddress inetAddr) {
                return inetAddr.getAddress().getHostAddress();
            }
            return remoteAddress != null ? remoteAddress.toString() : "-";
        } catch (Exception e) {
            return "-";
        }
    }

    private static ChannelFuture trackConnect(ChannelHandlerContext ctx, ChannelFuture connect) {
        ctx.channel().closeFuture().addListener(closed -> connect.channel().close());
        return connect;
    }

    @Override
    public void userEventTriggered(ChannelHandlerContext ctx, Object event) {
        if (event instanceof IdleStateEvent idle && idle.state() == IdleState.ALL_IDLE) {
            ctx.close();
        } else {
            ctx.fireUserEventTriggered(event);
        }
    }

    @Override
    public void handlerRemoved(ChannelHandlerContext ctx) {
        if (ctx.pipeline().get(IdleStateHandler.class) != null) {
            ctx.pipeline().remove(IdleStateHandler.class);
        }
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        log.debug("SOCKS5 handler exception: {}", cause.getMessage());
        ctx.close();
    }
}
