package app.organicmaps.trace;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.StringWriter;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.FutureTask;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class OsmTraceUploadTest
{
  private static final long START = 1_766_577_600_000L; // 2025-12-24T12:00:00Z

  @Rule
  public final TemporaryFolder mFolder = new TemporaryFolder();

  private static NavigationTrace makeTrace()
  {
    final NavigationTrace trace = new NavigationTrace();
    trace.add(new NavigationTrace.Point(23.0, 113.0, 12.34, true, START));
    trace.add(new NavigationTrace.Point(23.01, 113.0, 0, false, START + 60_000));
    return trace;
  }

  @Test
  public void gpxHasPointsAndEscapedTitle() throws IOException
  {
    final StringWriter out = new StringWriter();
    makeTrace().writeGpx(out, "A & B → <C>", "d");
    final String gpx = out.toString();
    assertTrue(gpx.contains("<name>A &amp; B → &lt;C&gt;</name>"));
    assertTrue(gpx.contains("<trkpt lat=\"23.0000000\" lon=\"113.0000000\"><ele>12.3</ele>"
                            + "<time>2025-12-24T12:00:00.000Z</time></trkpt>"));
    assertTrue(gpx.contains("<trkpt lat=\"23.0100000\" lon=\"113.0000000\"><time>2025-12-24T12:01:00.000Z</time>"));
  }

  @Test
  public void distanceAndOutdatedPoints()
  {
    final NavigationTrace trace = makeTrace();
    trace.add(new NavigationTrace.Point(24.0, 113.0, 0, false, START + 60_000));
    assertEquals(2, trace.size());
    assertEquals(1112, trace.getDistanceM(), 1);
    assertEquals(START + 60_000, trace.getEndTimeMs());
  }

  @Test
  public void longDescriptionIsLimited()
  {
    assertEquals("short", OsmTraceApi.limitDescription("short"));
    final String limited = OsmTraceApi.limitDescription("路".repeat(300));
    assertEquals(OsmTraceApi.MAX_DESCRIPTION_LENGTH, limited.length());
    assertTrue(limited.endsWith("…"));
  }

  @Test
  public void temporaryErrors()
  {
    assertTrue(OsmTraceApi.isTemporaryError(503));
    assertTrue(OsmTraceApi.isTemporaryError(429));
    assertFalse(OsmTraceApi.isTemporaryError(400));
  }

  @Test
  public void failedTraceStaysInQueueAndIsUploadedLater() throws Exception
  {
    final TraceQueue queue = new TraceQueue(mFolder.getRoot());
    queue.add(makeTrace(), "title", "驾车导航轨迹：起点 → 终点");

    final TraceQueue.Entry entry = queue.getAll().get(0);
    upload(entry, 500);
    assertEquals(1, queue.size());

    final String request = upload(entry, 200);
    entry.delete();

    assertTrue(request.startsWith("POST /api/0.6/gpx/create HTTP/1.1\r\n"));
    assertTrue(request.contains("Authorization: Bearer token\r\n"));
    assertTrue(request.contains("name=\"description\"\r\n\r\n驾车导航轨迹：起点 → 终点\r\n"));
    assertTrue(request.contains("name=\"visibility\"\r\n\r\nprivate\r\n"));
    assertTrue(request.contains("name=\"file\"; filename=\"navigation_" + START + ".gpx\""));
    assertTrue(request.contains("</gpx>"));
    assertEquals(List.of(), queue.getAll());
    assertEquals(0, mFolder.getRoot().list().length);

    // No connection.
    queue.add(makeTrace(), "title", "d");
    final int closedPort;
    try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress()))
    {
      closedPort = socket.getLocalPort();
    }
    assertThrows(IOException.class,
                 () -> OsmTraceApi.upload(getUrl(closedPort), "token", queue.getAll().get(0).gpx(), "d", "private"));
    assertEquals(1, queue.size());
  }

  private static String getUrl(int port)
  {
    return "http://127.0.0.1:" + port + OsmTraceApi.CREATE_PATH;
  }

  /** Uploads to a local server which answers with |code|, returns the received request without chunk headers. */
  private static String upload(TraceQueue.Entry entry, int code) throws Exception
  {
    try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress()))
    {
      final FutureTask<String> request = new FutureTask<>(() -> serve(server, code));
      new Thread(request).start();
      assertEquals(code, OsmTraceApi.upload(getUrl(server.getLocalPort()), "token", entry.gpx(), entry.description(),
                                            "private"));
      return request.get();
    }
  }

  private static String serve(ServerSocket server, int code) throws IOException
  {
    try (Socket socket = server.accept())
    {
      final InputStream in = socket.getInputStream();
      final ByteArrayOutputStream request = new ByteArrayOutputStream();
      for (String line = readLine(in); !line.isEmpty(); line = readLine(in))
        request.write((line + "\r\n").getBytes(StandardCharsets.UTF_8));
      for (int size = Integer.parseInt(readLine(in), 16); size > 0; size = Integer.parseInt(readLine(in), 16))
      {
        request.write(in.readNBytes(size));
        readLine(in);
      }
      readLine(in);
      socket.getOutputStream().write(
          ("HTTP/1.1 " + code + " Status\r\nContent-Length: 0\r\n\r\n").getBytes(StandardCharsets.UTF_8));
      return request.toString("UTF-8");
    }
  }

  private static String readLine(InputStream in) throws IOException
  {
    final StringBuilder line = new StringBuilder();
    for (int c = in.read(); c != '\n' && c != -1; c = in.read())
      if (c != '\r')
        line.append((char) c);
    return line.toString();
  }
}
