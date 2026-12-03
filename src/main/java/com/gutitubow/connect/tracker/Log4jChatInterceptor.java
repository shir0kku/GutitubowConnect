package com.gutitubow.connect.tracker;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;

import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * Gutitubowプラグインがコンソール／ブロードキャストに出力するチャットログを
 * Log4j2 Appender でリアルタイムに読み取るインターセプター
 */
public class Log4jChatInterceptor {

    private static final String APPENDER_NAME = "GutitubowConnectLogInterceptor";
    private static final Pattern ANSI_PATTERN = Pattern.compile("\u001B\\[[;\\d]*[ -/]*[@-~]");
    private static final Pattern LEGACY_COLOR_PATTERN = Pattern.compile("[§&][0-9A-FK-ORa-fk-or]");

    private final Consumer<String> lineConsumer;
    private InternalAppender appender;

    public Log4jChatInterceptor(Consumer<String> lineConsumer) {
        this.lineConsumer = lineConsumer;
    }

    public void attach() {
        detach();
        Logger rootLogger = (Logger) LogManager.getRootLogger();
        this.appender = new InternalAppender(lineConsumer);
        this.appender.start();
        rootLogger.addAppender(this.appender);
    }

    public void detach() {
        if (this.appender != null) {
            Logger rootLogger = (Logger) LogManager.getRootLogger();
            rootLogger.removeAppender(this.appender);
            this.appender.stop();
            this.appender = null;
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
        private final Consumer<String> consumer;

        private InternalAppender(Consumer<String> consumer) {
            super(APPENDER_NAME, null, null, true, Property.EMPTY_ARRAY);
            this.consumer = consumer;
        }

        @Override
        public void append(LogEvent event) {
            if (event == null || event.getMessage() == null) {
                return;
            }
            // 自プラグインのログは無視して無限ループを防止
            String loggerName = event.getLoggerName();
            if (loggerName != null && loggerName.contains("GutitubowConnect")) {
                return;
            }
            String formatted = event.getMessage().getFormattedMessage();
            if (formatted == null || formatted.isBlank()) {
                return;
            }
            if (formatted.contains("[GutitubowConnect]")) {
                return;
            }
            String cleaned = stripColors(formatted);
            if (!cleaned.isBlank()) {
                consumer.accept(cleaned);
            }
        }
    }
}
