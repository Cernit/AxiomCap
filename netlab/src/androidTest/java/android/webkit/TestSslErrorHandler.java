package android.webkit;

/**
 * Instrumentation test stub for recording SslErrorHandler.proceed()/cancel() calls.
 */
public class TestSslErrorHandler extends SslErrorHandler {
    public boolean proceeded = false;
    public boolean canceled = false;

    public TestSslErrorHandler() {
        super();
    }

    @Override
    public void proceed() {
        proceeded = true;
    }

    @Override
    public void cancel() {
        canceled = true;
    }
}
