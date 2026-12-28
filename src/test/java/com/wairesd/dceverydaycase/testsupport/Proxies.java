package com.wairesd.dceverydaycase.testsupport;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.function.Function;

/**
 * Builds interface stubs without pulling a mocking library into the build.
 *
 * <p>Any method that is not described by the behaviour function fails loudly: a test that
 * silently depends on an unstubbed call would otherwise read {@code null} and hide a defect.
 */
public final class Proxies {

    private Proxies() {
    }

    /**
     * @param type      interface to implement
     * @param behaviour handler: method -&gt; return value, or throw to signal failure
     */
    public static <T> T of(Class<T> type, Function<Method, Object> behaviour) {
        return withArgs(type, (method, args) -> behaviour.apply(method));
    }

    /** Same as {@link #of}, but the handler also sees the invocation arguments. */
    public static <T> T withArgs(Class<T> type, Behaviour<T> behaviour) {
        Object target = Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type},
                new Handler(type, behaviour));
        return type.cast(target);
    }

    /** Invocation handler contract: return the stubbed value or throw to fail the test. */
    public interface Behaviour<T> {
        Object handle(Method method, Object[] args);
    }

    /** Stub whose every call throws; usable when the type is only passed around, never invoked. */
    public static <T> T unused(Class<T> type) {
        return of(type, method -> {
            throw new AssertionError("Unexpected call " + type.getSimpleName() + "#" + method.getName());
        });
    }

    private static final class Handler implements InvocationHandler {
        private final Class<?> type;
        private final Behaviour<?> behaviour;

        Handler(Class<?> type, Behaviour<?> behaviour) {
            this.type = type;
            this.behaviour = behaviour;
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) {
            switch (method.getName()) {
                case "toString":
                    return "Proxy<" + type.getSimpleName() + ">";
                case "hashCode":
                    return System.identityHashCode(proxy);
                case "equals":
                    return proxy == (args == null ? null : args[0]);
                default:
                    return behaviour.handle(method, args);
            }
        }
    }
}
