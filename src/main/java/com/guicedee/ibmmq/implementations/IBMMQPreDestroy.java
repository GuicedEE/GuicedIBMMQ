package com.guicedee.ibmmq.implementations;

import com.guicedee.client.services.lifecycle.IGuicePreDestroy;
import lombok.extern.log4j.Log4j2;

import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Cleans up IBM MQ JMS consumers, publishers, and connections on application shutdown.
 */
@Log4j2
public class IBMMQPreDestroy implements IGuicePreDestroy<IBMMQPreDestroy> {
    @Override
    public void onDestroy() {
        log.info("Shutting down IBM MQ consumers and connections...");
        var pollers = IBMMQPostStartup.stopPolling();

        // Close all JMS consumers
        IBMMQPostStartup.getJmsConsumers().forEach((key, consumer) -> {
            try {
                consumer.close();
                log.debug("IBM MQ consumer '{}' closed.", key);
            } catch (Exception e) {
                log.error("Error closing IBM MQ consumer '{}'", key, e);
            }
        });

        if (pollers != null) {
            try {
                if (!pollers.awaitTermination(30, TimeUnit.SECONDS)) {
                    pollers.shutdownNow();
                    log.error("IBM MQ pollers did not stop within 30 seconds");
                }
            } catch (InterruptedException interrupted) {
                pollers.shutdownNow();
                Thread.currentThread().interrupt();
            }
        }

        // Close all JMS contexts
        IBMMQPostStartup.getConsumerContexts().forEach((key, context) -> {
            try {
                context.close();
                log.debug("IBM MQ JMS context '{}' closed.", key);
            } catch (Exception e) {
                log.error("Error closing IBM MQ JMS context '{}'", key, e);
            }
        });

        List.copyOf(IBMMQModule.ownedPublishers).forEach(com.guicedee.ibmmq.IBMMQPublisher::close);
        IBMMQModule.ownedPublishers.clear();
        IBMMQPostStartup.getJmsConsumers().clear();
        IBMMQPostStartup.getConsumerContexts().clear();
        IBMMQModule.getConnectionFactories().clear();
        IBMMQPreStartup.clearDiscovery();

        log.info("IBM MQ shutdown complete.");
    }

    @Override
    public Integer shutdownSortOrder() {
        return Integer.MAX_VALUE - 1000;
    }
}
