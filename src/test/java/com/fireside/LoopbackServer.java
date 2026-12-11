package com.fireside;

import java.io.IOException;
import java.net.InetAddress;
import okhttp3.mockwebserver.MockWebServer;

/**
 * Starts a {@link MockWebServer} on 127.0.0.1 and gives its URL with that
 * host. {@code MockWebServer.url()} uses the canonical host name, which can be
 * the machine's name instead of a loopback host, and the plugin only sends
 * plain http to loopback.
 */
public final class LoopbackServer
{
	private LoopbackServer()
	{
	}

	/** @param port the port, or 0 for any free port */
	public static void start(MockWebServer server, int port) throws IOException
	{
		server.start(InetAddress.getByName("127.0.0.1"), port);
	}

	public static void start(MockWebServer server) throws IOException
	{
		start(server, 0);
	}

	/** The server's base URL, e.g. {@code http://127.0.0.1:41234/}. */
	public static String url(MockWebServer server)
	{
		return server.url("/").newBuilder().host("127.0.0.1").build().toString();
	}
}
