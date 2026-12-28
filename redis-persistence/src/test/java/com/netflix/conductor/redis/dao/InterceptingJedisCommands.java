/*
 * Copyright 2026 Conductor Authors.
 * <p>
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file except in compliance with
 * the License. You may obtain a copy of the License at
 * <p>
 * http://www.apache.org/licenses/LICENSE-2.0
 * <p>
 * Unless required by applicable law or agreed to in writing, software distributed under the License is distributed on
 * an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the License for the
 * specific language governing permissions and limitations under the License.
 */
package com.netflix.conductor.redis.dao;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;

import com.netflix.conductor.redis.jedis.JedisCommands;

/**
 * Wraps real {@link JedisCommands} for tests: it counts the commands a caller sends and runs a hook
 * before or after one of them. A test uses the hook to fail a command or to let another server act
 * between two commands.
 */
final class InterceptingJedisCommands implements InvocationHandler {

    /** Runs around the commands that the wrapped object receives. */
    interface Hook {
        /** Runs before command number {@code index} (from 1) is sent. */
        default void before(int index, String command) {}

        /** Runs after command number {@code index} (from 1) was executed by Redis. */
        default void after(int index, String command) {}
    }

    private final JedisCommands delegate;
    private final List<String> commands = new ArrayList<>();
    private Hook hook;
    private boolean inHook;

    private InterceptingJedisCommands(JedisCommands delegate) {
        this.delegate = delegate;
    }

    static InterceptingJedisCommands of(JedisCommands delegate) {
        return new InterceptingJedisCommands(delegate);
    }

    JedisCommands commands() {
        return (JedisCommands)
                Proxy.newProxyInstance(
                        JedisCommands.class.getClassLoader(),
                        new Class<?>[] {JedisCommands.class},
                        this);
    }

    /** Forgets the commands seen until now and sets the hook; null for no hook. */
    synchronized void start(Hook newHook) {
        commands.clear();
        hook = newHook;
    }

    /** The names of the commands sent since {@link #start}, in order. */
    synchronized List<String> sent() {
        return new ArrayList<>(commands);
    }

    @Override
    public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
        if (method.getDeclaringClass() == Object.class) {
            return method.invoke(delegate, args);
        }
        int index;
        Hook current;
        synchronized (this) {
            // commands that a hook sends through this same object are not the caller's
            current = inHook ? null : hook;
            if (!inHook) {
                commands.add(method.getName());
            }
            index = commands.size();
        }
        if (current != null) {
            runHook(() -> current.before(index, method.getName()));
        }
        Object result;
        try {
            result = method.invoke(delegate, args);
        } catch (InvocationTargetException e) {
            throw e.getTargetException();
        }
        if (current != null) {
            runHook(() -> current.after(index, method.getName()));
        }
        return result;
    }

    private void runHook(Runnable body) {
        synchronized (this) {
            inHook = true;
        }
        try {
            body.run();
        } finally {
            synchronized (this) {
                inHook = false;
            }
        }
    }
}
