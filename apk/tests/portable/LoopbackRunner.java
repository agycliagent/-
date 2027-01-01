import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.cert.Certificate;
import javax.net.ssl.HttpsURLConnection;

public class LoopbackRunner {
  static class Mock extends HttpsURLConnection {
    final ByteArrayOutputStream data = new ByteArrayOutputStream();
    HttpURLConnection loop;

    Mock(URL u) {
      super(u);
    }

    @Override
    public String getCipherSuite() {
      throw new UnsupportedOperationException();
    }

    @Override
    public Certificate[] getLocalCertificates() {
      throw new UnsupportedOperationException();
    }

    @Override
    public Certificate[] getServerCertificates() {
      throw new UnsupportedOperationException();
    }

    @Override
    public void disconnect() {
      if (loop != null) loop.disconnect();
    }

    @Override
    public boolean usingProxy() {
      return false;
    }

    @Override
    public OutputStream getOutputStream() {
      return data;
    }

    @Override
    public void connect() throws IOException {
      if (loop != null) return;
      if (!"POST".equals(getRequestMethod())
          || !"{}".equals(new String(data.toByteArray(), StandardCharsets.UTF_8))
          || getInstanceFollowRedirects())
        throw new IOException("Only an empty JSON POST without redirection is expected");
      Path root = Paths.get(System.getenv("FLOW_DIR"));
      String host =
          new String(Files.readAllBytes(root.resolve("local-addr")), StandardCharsets.US_ASCII)
              .trim();
      if (!host.matches("127[.]0[.]0[.]1:[0-9]+")) throw new IOException("loopback only");
      loop = (HttpURLConnection) new URL("http://" + host + "/mcp").openConnection(Proxy.NO_PROXY);
      loop.setConnectTimeout(2000);
      loop.setReadTimeout(2000);
      loop.setInstanceFollowRedirects(false);
      loop.setRequestMethod("POST");
      loop.setRequestProperty("Content-Type", "application/json");
      loop.setDoOutput(true);
      loop.setFixedLengthStreamingMode(2);
      try (OutputStream os = loop.getOutputStream()) {
        data.writeTo(os);
      }
    }

    @Override
    public int getResponseCode() throws IOException {
      connect();
      int code = loop.getResponseCode();
      System.out.println("Mock URL transport --> isolated loopback MCP, HTTP " + code);
      return code;
    }

    @Override
    public String getHeaderField(String name) {
      String value = loop.getHeaderField(name);
      if ("WWW-Authenticate".equalsIgnoreCase(name) && value != null && value.contains(".")) {
        // Record only the public session part, omitting the changing timestamp.
        System.setProperty("phone.mock.session", value.substring(0, value.indexOf('.')));
      }
      return value;
    }
  }

  public static void main(String[] args) throws Exception {
    URL.setURLStreamHandlerFactory(
        protocol ->
            "https".equals(protocol)
                ? new URLStreamHandler() {
                  @Override
                  protected URLConnection openConnection(URL u) throws IOException {
                    if (!"https://test-only.trycloudflare.com/mcp".equals(u.toString()))
                      throw new IOException("Rejected non-fixture target");
                    return new Mock(u);
                  }

                  @Override
                  protected URLConnection openConnection(URL u, Proxy proxy) throws IOException {
                    return openConnection(u);
                  }
                }
                : null);
    if (!(new URL("https://test-only.trycloudflare.com/mcp").openConnection() instanceof Mock))
      throw new IllegalStateException("No isolated HTTPS test handler installed");
    System.setProperty("phone.mock.https", "ready");
    org.junit.runner.JUnitCore.main(args);
  }
}
