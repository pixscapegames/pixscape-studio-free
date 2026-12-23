package games.pixscape.html.client;

import com.badlogic.gdx.ApplicationAdapter;
import com.github.xpenatan.gdx.teavm.backends.web.WebApplication;
import com.github.xpenatan.gdx.teavm.backends.web.WebApplicationConfiguration;
import com.github.xpenatan.gdx.teavm.backends.web.assetloader.AssetDownloadImpl;
import com.github.xpenatan.gdx.teavm.backends.web.assetloader.AssetLoadImpl;
import com.github.xpenatan.gdx.teavm.backends.web.assetloader.AssetLoader;
import com.github.xpenatan.gdx.teavm.backends.web.assetloader.AssetLoaderListener;
import com.github.xpenatan.gdx.teavm.backends.web.assetloader.AssetType;
import com.github.xpenatan.gdx.teavm.backends.web.assetloader.WebBlob;
import org.teavm.jso.JSBody;

/** Read the current export at startup instead of compiling a project into the player. */
public final class TeaVMLauncher extends ApplicationAdapter {
    private AssetLoader assets;
    private int total = -1;
    private boolean failed;

    public static void main(String[] args) {
        WebApplicationConfiguration config = new WebApplicationConfiguration("canvas");
        config.useGL30 = true;
        config.width = config.height = 0;
        config.usePhysicalPixels = false;
        config.baseUrlProvider = TeaVMLauncher::baseUrl;
        new WebApplication(new PixscapeHtmlPreviewApp(), new TeaVMLauncher(), config);
    }

    @Override
    public void create() {
        // Keep the original file name in the virtual filesystem. Only encode the HTTP request.
        AssetDownloadImpl downloads = new AssetDownloadImpl(false) {
            @Override
            public void load(boolean async, String url, AssetType type, AssetLoaderListener<WebBlob> listener) {
                super.load(async, encodePath(url), type, new AssetLoaderListener<WebBlob>() {
                    @Override
                    public void onSuccess(String request, WebBlob result) {
                        listener.onSuccess(url, result);
                    }

                    @Override
                    public void onFailure(String request) {
                        failed = true;
                        showFailure("Cannot load " + url);
                        listener.onFailure(url);
                    }
                });
            }
        };
        assets = new AssetLoadImpl(baseUrl(), WebApplication.get(), downloads);
        assets.preload("assets.txt", new AssetLoaderListener<Void>() {
            @Override
            public void onSuccess(String url, Void result) {
                total = assets.getQueue();
            }
        });
    }

    @Override
    public void render() {
        if (failed || total < 0) {
            return;
        }
        int remaining = assets.getQueue() + assets.getDownloadingCount();
        progress(PixscapeHtmlPreviewApp.HTML_PRELOAD_SHARE * (1f - (float) remaining / Math.max(1, total)));
        if (!assets.isDownloading()) {
            WebApplication.get().setPreloadReady();
        }
    }

    @JSBody(script = "return new URL('.', location.href).href;")
    private static native String baseUrl();

    @JSBody(params = "url", script =
            "var root = new URL('.', location.href).href;" +
            "return root + url.slice(root.length).split('/').map(encodeURIComponent).join('/');")
    private static native String encodePath(String url);

    @JSBody(params = "value", script =
            "document.querySelector('.pixscape-preloader-meter-fill').style.width = (value * 100) + '%';")
    private static native void progress(float value);

    @JSBody(script = "return new URLSearchParams(location.search).get('lighting');")
    static native String lighting();

    @JSBody(script = "document.querySelector('.pixscape-preloader-meter').hidden = true; focusGameCanvas();")
    static native void focus();

    @JSBody(params = "message", script = "showError(message);")
    static native void showFailure(String message);
}
