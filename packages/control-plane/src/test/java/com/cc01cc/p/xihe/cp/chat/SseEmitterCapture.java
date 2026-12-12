package com.cc01cc.p.xihe.cp.chat;

import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyEmitter;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import java.io.IOException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

final class SseEmitterCapture {
    private final List<String> frames = new CopyOnWriteArrayList<>();
    private SseEmitterCapture() {
    }
    static SseEmitterCapture attach(SseEmitter emitter, IOException failWith) throws Exception {
        SseEmitterCapture capture = new SseEmitterCapture();
        Class<?> handlerType = Class.forName(
                "org.springframework.web.servlet.mvc.method.annotation.ResponseBodyEmitter$Handler");
        Object proxy = Proxy.newProxyInstance(handlerType.getClassLoader(), new Class<?>[] {handlerType},
                (instance, method, args) -> {
                    if ("send".equals(method.getName())) {
                        if (failWith != null) {
                            throw failWith;
                        }
                        capture.record(args);
                    }
                    return null;
                });
        Method initialize = ResponseBodyEmitter.class.getDeclaredMethod("initialize", handlerType);
        initialize.setAccessible(true);
        initialize.invoke(emitter, proxy);
        return capture;
    }
    private void record(Object[] args) {
        if (args == null || args.length == 0) {
            return;
        }
        if (args[0] instanceof Set<?> items) {
            for (Object item : items) {
                if (item instanceof ResponseBodyEmitter.DataWithMediaType data) {
                    frames.add(String.valueOf(data.getData()));
                } else {
                    frames.add(String.valueOf(item));
                }
            }
            return;
        }
        frames.add(String.valueOf(args[0]));
    }
    List<String> frames() {
        return frames;
    }
    boolean delivered(String needle) {
        return frames.stream().anyMatch(frame -> frame.contains(needle));
    }
}
