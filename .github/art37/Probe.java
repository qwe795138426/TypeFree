import android.app.AppComponentFactory;
import android.app.Service;
import android.os.Looper;

public final class Probe {
    public static void main(String[] args) {
        try {
            if (Looper.getMainLooper() == null) Looper.prepareMainLooper();
            // InputMethodService's WindowTokenClient needs a process ActivityThread.
            Class.forName("android.app.ActivityThread").getMethod("systemMain").invoke(null);
            String name = "com.typefree.ime.ime.TypeFreeInputMethodService";
            Service service = new AppComponentFactory().instantiateService(
                    Probe.class.getClassLoader(), name, null);
            if (!service.getClass().getName().equals(name)) throw new AssertionError();
            System.out.println("RESULT=CONSTRUCTED " + name);
        } catch (Throwable failure) {
            System.out.println("RESULT=FAILED " + failure.getClass().getName());
            for (Throwable t = failure; t != null; t = t.getCause()) {
                System.out.println(t.getClass().getName());
                if (t instanceof VerifyError) System.out.println(t.getMessage());
                for (StackTraceElement frame : t.getStackTrace()) System.out.println(frame);
            }
            System.exit(1);
        }
    }
}
