/*
 * Copyright 2012-2025 CodeLibs Project and the Others.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND,
 * either express or implied. See the License for the specific language
 * governing permissions and limitations under the License.
 */
package org.codelibs.fess.ds.github;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;

/** Keeps the log messages of one class, for assertions on warnings. */
public final class TestLogAppender extends AbstractAppender {

    private final List<LogEvent> events = new CopyOnWriteArrayList<>();

    private final Logger logger;

    private TestLogAppender(final Class<?> loggedClass) {
        super("test-capture", null, null, false, Property.EMPTY_ARRAY);
        this.logger = (Logger) LogManager.getLogger(loggedClass);
    }

    public static TestLogAppender attachTo(final Class<?> loggedClass) {
        final TestLogAppender appender = new TestLogAppender(loggedClass);
        appender.start();
        appender.logger.addAppender(appender);
        return appender;
    }

    @Override
    public void append(final LogEvent event) {
        events.add(event.toImmutable());
    }

    public void detach() {
        logger.removeAppender(this);
        stop();
    }

    public List<String> warnings() {
        return events.stream()
                .filter(event -> event.getLevel().equals(Level.WARN))
                .map(event -> event.getMessage().getFormattedMessage())
                .toList();
    }
}
