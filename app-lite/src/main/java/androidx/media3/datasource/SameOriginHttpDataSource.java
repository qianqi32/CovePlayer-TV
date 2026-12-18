package androidx.media3.datasource;

import android.os.Build;
import com.coveplayer.core.Server;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLSocketFactory;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URL;

// Media3 1.1.1 只在包内开放连接钩子。让 Media3 逐跳处理重定向，
// 在写入认证头之前检查每个目标，避免旧系统自动转发跨域请求。
@SuppressWarnings("deprecation")
public final class SameOriginHttpDataSource extends DefaultHttpDataSource {
    private final Server server;

    private final SSLSocketFactory sockets;

    public SameOriginHttpDataSource(Server server, SSLSocketFactory sockets) {
        super("CovePlayer TV Lite", DEFAULT_CONNECT_TIMEOUT_MILLIS,
                DEFAULT_READ_TIMEOUT_MILLIS, true, new HttpDataSource.RequestProperties());
        this.server = server;
        this.sockets = sockets;
    }

    @Override
    HttpURLConnection openConnection(URL url) throws IOException {
        if (!server.sameServer(url.toString())) {
            throw new IOException("拒绝非同源媒体重定向");
        }
        HttpURLConnection connection = super.openConnection(url);
        if (Build.VERSION.SDK_INT < 21) {
            // Android 4.x 的系统连接默认协议可能与登录不同，沿用 OkHttp 选择的 TLS 上下文。
            ((HttpsURLConnection) connection).setSSLSocketFactory(sockets);
        }
        return connection;
    }
}
