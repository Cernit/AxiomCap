package dev.axiomcap.unpin;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

/**
 * Reusable LSPlant method hook container.
 * LSPlant invokes {@link #handleHook(Object[])} with boxed arguments (args[0] is {@code this}
 * for instance methods; static methods receive parameters starting at args[0]).
 */
public final class MethodHooker {
    public interface HookCallback {
        Object invoke(MethodHooker hooker, Object[] args) throws Throwable;
    }

    private static final Method HANDLE_HOOK_METHOD;

    static {
        try {
            HANDLE_HOOK_METHOD = MethodHooker.class.getDeclaredMethod("handleHook", Object[].class);
            HANDLE_HOOK_METHOD.setAccessible(true);
        } catch (Throwable t) {
            throw new ExceptionInInitializerError(t);
        }
    }

    private final boolean isStatic;
    private final HookCallback callback;
    private volatile Method backup;

    private MethodHooker(boolean isStatic, HookCallback callback) {
        this.isStatic = isStatic;
        this.callback = callback;
    }

    public static MethodHooker install(Method target, HookCallback callback) {
        if (target == null || callback == null) return null;
        try {
            target.setAccessible(true);
            boolean stat = Modifier.isStatic(target.getModifiers());
            MethodHooker hooker = new MethodHooker(stat, callback);
            Object backupObj = NativeBridge.nativeHook(target, hooker, HANDLE_HOOK_METHOD);
            if (!(backupObj instanceof Method)) {
                return null;
            }
            Method backupMethod = (Method) backupObj;
            backupMethod.setAccessible(true);
            hooker.backup = backupMethod;
            return hooker;
        } catch (Throwable ignored) {
            return null;
        }
    }

    public Object handleHook(Object[] args) throws Throwable {
        if (backup == null) {
            return null;
        }
        return callback.invoke(this, args);
    }

    public Object invokeBackup(Object[] args) throws Throwable {
        Method b = backup;
        if (b == null) return null;
        try {
            if (isStatic) {
                return b.invoke(null, args == null ? new Object[0] : args);
            }
            if (args == null || args.length == 0) {
                return b.invoke(null);
            }
            Object receiver = args[0];
            int paramCount = args.length - 1;
            Object[] params = new Object[paramCount];
            if (paramCount > 0) {
                System.arraycopy(args, 1, params, 0, paramCount);
            }
            return b.invoke(receiver, params);
        } catch (InvocationTargetException ite) {
            Throwable cause = ite.getTargetException();
            throw (cause != null) ? cause : ite;
        }
    }

    public Object invokeBackupWithParams(Object receiver, Object... params) throws Throwable {
        Method b = backup;
        if (b == null) return null;
        try {
            return b.invoke(isStatic ? null : receiver, params);
        } catch (InvocationTargetException ite) {
            Throwable cause = ite.getTargetException();
            throw (cause != null) ? cause : ite;
        }
    }
}
