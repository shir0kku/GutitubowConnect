package com.gutitubow.connect.tracker;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * Gutitubowプラグインがコンソール／ブロードキャストに出力するチャットログを
 * Log4j2 Appender で非同期・再帰安全に読み取るインターセプター
 */
public class Log4jChatInterceptor {

    private static final String APPENDER_NAME = "GutitubowConnectLogInterceptor";
    private static final Pattern ANSI_PATTERN = Pattern.compile("\u001B\\[[;\\d]*[ -/]*[@-~]");
    private static final Pattern LEGACY_COLOR_PATTERN = Pattern.compile("[§&][0-9A-FK-ORa-fk-or]");

    private final Consumer<String> lineConsumer;
    private InternalAppender appender;
    private ExecutorService dispatchExecutor;

    public Log4jChatInterceptor(Consumer<String> lineConsumer) {
        this.lineConsumer = lineConsumer;
    }

    public synchronized void attach() {
        detach();
        this.dispatchExecutor = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "GutitubowConnect-LogParser");
            t.setDaemon(true);
            return t;
        });
        Logger rootLogger = (Logger) LogManager.getRootLogger();
        this.appender = new InternalAppender(lineConsumer, dispatchExecutor);
        this.appender.start();
        rootLogger.addAppender(this.appender);
    }

    public synchronized void detach() {
        if (this.appender != null) {
            Logger rootLogger = (Logger) LogManager.getRootLogger();
            rootLogger.removeAppender(this.appender);
            this.appender.stop();
            this.appender = null;
        }
        if (this.dispatchExecutor != null) {
            this.dispatchExecutor.shutdownNow();
            this.dispatchExecutor = null;
        }
    }

    public static String stripColors(String raw) {
        if (raw == null) {
            return "";
        }
        String noAnsi = ANSI_PATTERN.matcher(raw).replaceAll("");
        return LEGACY_COLOR_PATTERN.matcher(noAnsi).replaceAll("").trim();
    }

    private static final class InternalAppender extends AbstractAppender {
        private static final ThreadLocal<Boolean> IN_APPEND = ThreadLocal.withInitial(() -> Boolean.FALSE);

        private final Consumer<String> consumer;
        private final ExecutorService executor;

        private InternalAppender(Consumer<String> consumer, ExecutorService executor) {
            super(APPENDER_NAME, null, null, true, Property.EMPTY_ARRAY);
            this.consumer = consumer;
            this.executor = executor;
        }

        @Override
        public void append(LogEvent event) {
            // 同一スレッドからの再帰呼び出しを確実に遮断
            if (Boolean.TRUE.equals(IN_APPEND.get())) {
                return;
            }
            if (event == null || event.getMessage() == null) {
                return;
            }
            IN_APPEND.set(Boolean.TRUE);
            try {
                String loggerName = event.getLoggerName();
                if (loggerName != null && loggerName.contains("GutitubowConnect")) {
                    return;
                }
                String formatted = event.getMessage().getFormattedMessage();
                if (formatted == null || formatted.isBlank()) {
                    return;
                }
                if (formatted.contains("[GutitubowConnect]") || formatted.contains("GutitubowConnectLogInterceptor")) {
                    return;
                }
                // 複数行のブロードキャスト（例: "\n§lGame Set!\n1位: ..."）を1行ずつ分割して解析へ渡す
                String[] rawLines = formatted.split("\\r?\\n");
                for (String rawLine : rawLines) {
                    String cleaned = stripColors(rawLine);
                    if (!cleaned.isBlank() && !executor.isShutdown()) {
                        executor.execute(() -> {
                            try {
                                consumer.accept(cleaned);
                            } catch (Throwable ignored) {
                            }
                        });
                    }
                }
            } finally {
                IN_APPEND.set(Boolean.FALSE);
            }
        }
    }
}
