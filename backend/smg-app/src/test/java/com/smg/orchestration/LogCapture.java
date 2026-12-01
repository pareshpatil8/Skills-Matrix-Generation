package com.smg.orchestration;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.IThrowableProxy;
import ch.qos.logback.core.read.ListAppender;
import java.util.stream.Collectors;
import org.slf4j.LoggerFactory;

/** Captures every log event (root at DEBUG) while open. */
final class LogCapture implements AutoCloseable {
  private final Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
  private final Level previous = root.getLevel();
  private final ListAppender<ILoggingEvent> appender = new ListAppender<>();

  LogCapture() {
    appender.start();
    root.addAppender(appender);
    root.setLevel(Level.DEBUG);
  }

  /** Level, message and throwable chain of every captured event, one per line. */
  String text() {
    synchronized (appender) { // AppenderBase.doAppend locks the appender
      return appender.list.stream().map(e -> e.getLevel() + " " + e.getFormattedMessage() + throwable(e.getThrowableProxy()))
          .collect(Collectors.joining("\n"));
    }
  }

  private static String throwable(IThrowableProxy t) {
    return t == null ? "" : " | " + t.getClassName() + ": " + t.getMessage() + throwable(t.getCause());
  }

  @Override
  public void close() {
    root.detachAppender(appender);
    root.setLevel(previous);
  }
}
