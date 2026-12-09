package com.guicedee.ibmmq.test.reset;

import com.google.inject.Key;
import com.google.inject.name.Names;
import com.guicedee.client.IGuiceContext;
import com.guicedee.client.services.IGuiceDiscovery;
import com.guicedee.ibmmq.IBMMQConnectionOptions;
import com.guicedee.ibmmq.IBMMQConsumer;
import com.guicedee.ibmmq.IBMMQPublisher;
import com.guicedee.ibmmq.IBMMQQueueDefinition;
import com.guicedee.ibmmq.IBMMQQueueOptions;
import com.guicedee.ibmmq.implementations.IBMMQModule;
import com.guicedee.ibmmq.implementations.IBMMQPostStartup;
import com.guicedee.ibmmq.implementations.IBMMQPreStartup;
import com.ibm.msg.client.jakarta.jms.JmsFactoryFactory;
import com.ibm.msg.client.jakarta.wmq.WMQConstants;
import jakarta.jms.JMSContext;
import jakarta.jms.JMSException;
import jakarta.jms.Message;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

@Tag("integration")
public class IBMMQResetTest {
    private static final String ENABLED = "GUICEDEE_IBMMQ_RESET_FIXTURE";
    private static final String QUEUE = "IBMMQ_RESET_QUEUE_QUEUE_NAME";
    private static final String A = "DEV.QUEUE.1";
    private static final String B = "DEV.QUEUE.2";
    private static final String CALLER = "DEV.QUEUE.3";
    private static final LinkedBlockingQueue<String> RECEIVED = new LinkedBlockingQueue<>();

    @Test
    void resetsSubscriptionsPublishersAndPollersInOneProcess() throws Exception {
        var image = DockerImageName.parse("icr.io/ibm-messaging/mq:9.4.0.25-r2@sha256:ed6bb76a02fa9b2d14c2a5425f6ac7a52eaeaba705c61feb55433f7e63cce0c9");
        String password = "fixture-passw0rd";
        try (var broker = new GenericContainer<>(image)
                .withExposedPorts(1414)
                .withEnv("LICENSE", "accept")
                .withEnv("MQ_QMGR_NAME", "QM1")
                .withEnv("MQ_APP_PASSWORD", password)
                .waitingFor(Wait.forSuccessfulCommand("chkmqready").withStartupTimeout(Duration.ofMinutes(3)))) {
            broker.start();
            var context = IGuiceContext.instance();
            Map<String, String> properties = new HashMap<>();
            long idlePollers = pollerCount();
            try {
                set(properties, "GUICEDEE_DISCOVERY_MODE", "spi");
                set(properties, ENABLED, "true");
                set(properties, QUEUE, A);
                set(properties, "IBMMQ_RESET_CONNECTION_HOST", broker.getHost());
                set(properties, "IBMMQ_RESET_CONNECTION_PORT", String.valueOf(broker.getMappedPort(1414)));
                set(properties, "IBMMQ_RESET_CONNECTION_PASSWORD", password);

                // Caller-owned JMS context and consumer on another queue: Guice must never touch them.
                var factory = JmsFactoryFactory.getInstance(WMQConstants.JAKARTA_WMQ_PROVIDER).createConnectionFactory();
                factory.setStringProperty(WMQConstants.WMQ_HOST_NAME, broker.getHost());
                factory.setIntProperty(WMQConstants.WMQ_PORT, broker.getMappedPort(1414));
                factory.setStringProperty(WMQConstants.WMQ_QUEUE_MANAGER, "QM1");
                factory.setStringProperty(WMQConstants.WMQ_CHANNEL, "DEV.APP.SVRCONN");
                factory.setIntProperty(WMQConstants.WMQ_CONNECTION_MODE, WMQConstants.WMQ_CM_CLIENT);
                factory.setBooleanProperty(WMQConstants.USER_AUTHENTICATION_MQCSP, true);
                try (JMSContext caller = factory.createContext("app", password)) {
                var callerQueue = caller.createQueue("queue:///" + CALLER);
                var callerConsumer = caller.createConsumer(callerQueue);
                caller.createProducer().send(callerQueue, "caller-before");
                assertEquals("caller-before", callerConsumer.receiveBody(String.class, 5000));

                var first = context.inject();
                awaitReady(context);
                assertQueueHandles(broker, A, 1);
                var oldPublisher = first.getInstance(publisher(A));
                publish(oldPublisher, "message-a");
                context.destroy();
                assertQueueHandles(broker, A, 0);
                assertClean(idlePollers);

                System.setProperty(QUEUE, B);
                var second = context.inject();
                awaitReady(context);
                assertNotSame(first, second);
                assertNull(second.getExistingBinding(publisher(A)));
                assertQueueHandles(broker, A, 0);
                assertQueueHandles(broker, B, 1);
                publish(second.getInstance(publisher(B)), "message-b");
                context.destroy();
                assertQueueHandles(broker, B, 0);
                assertClean(idlePollers);
                assertQueueHandles(broker, CALLER, 1);
                caller.createProducer().send(callerQueue, "caller-after");
                assertEquals("caller-after", callerConsumer.receiveBody(String.class, 5000));
                oldPublisher.publish("stale-publisher");
                assertQueueHandles(broker, A, 0);

                System.setProperty(QUEUE, "DEV.LIFECYCLE.MISSING");
                context.inject();
                var failure = assertThrows(ExecutionException.class, () -> awaitReady(context));
                assertTrue(failure.toString().contains("DEV.LIFECYCLE.MISSING"), failure.toString());
                assertFalse(IBMMQPostStartup.getConsumerContexts().isEmpty(), "Expected a partial JMS context");
                context.destroy();
                assertClean(idlePollers);

                System.setProperty(ENABLED, "false");
                var disabled = context.inject();
                awaitReady(context);
                assertNull(disabled.getExistingBinding(publisher(B)));
                assertClean(idlePollers);
                assertQueueHandles(broker, CALLER, 1);
                System.out.println("IBMMQ_RESET_OK A=1 B=1 afterDestroy=0 pollers=0 failedStart=clean disabled=0 caller=intact");
                }
            } finally {
                try {
                    context.destroy();
                } finally {
                    properties.forEach((key, previous) -> {
                        if (previous == null) System.clearProperty(key);
                        else System.setProperty(key, previous);
                    });
                    RECEIVED.clear();
                }
            }
        }
    }

    private static void assertQueueHandles(GenericContainer<?> broker, String queue, int expected) throws Exception {
        var result = broker.execInContainer("sh", "-c",
                "printf '%s\\n' 'DISPLAY QSTATUS(" + queue + ") TYPE(QUEUE) IPPROCS OPPROCS CURDEPTH' | runmqsc QM1");
        assertEquals(0, result.getExitCode(), result.getStdout() + result.getStderr());
        assertTrue(Pattern.compile("IPPROCS\\(" + expected + "\\)").matcher(result.getStdout()).find(), result.getStdout());
        if (expected == 0) {
            assertTrue(result.getStdout().contains("OPPROCS(0)"), result.getStdout());
            assertTrue(result.getStdout().contains("CURDEPTH(0)"), result.getStdout());
        }
    }

    private static long pollerCount() {
        return Thread.getAllStackTraces().keySet().stream()
                .filter(thread -> thread.isAlive() && thread.getName().equals("ibmmq-consumer-poller")).count();
    }

    private static void assertClean(long idlePollers) {
        assertTrue(IBMMQPostStartup.getJmsConsumers().isEmpty());
        assertTrue(IBMMQPostStartup.getConsumerContexts().isEmpty());
        assertTrue(IBMMQModule.getConnectionFactories().isEmpty());
        assertTrue(IBMMQPreStartup.getPackageConnections().isEmpty());
        assertTrue(IBMMQPreStartup.getQueueConsumerDefinitions().isEmpty());
        assertEquals(idlePollers, pollerCount());
    }

    private static void awaitReady(IGuiceContext context) throws Exception {
        context.getLoadingFinished().toCompletionStage().toCompletableFuture().get(25, TimeUnit.SECONDS);
    }

    private static void publish(IBMMQPublisher publisher, String message) throws Exception {
        publisher.publish(message);
        assertEquals(message, RECEIVED.poll(15, TimeUnit.SECONDS));
        assertNull(RECEIVED.poll(500, TimeUnit.MILLISECONDS), "Unexpected duplicate delivery");
    }

    private static Key<IBMMQPublisher> publisher(String queue) {
        return Key.get(IBMMQPublisher.class, Names.named(queue));
    }

    private static void set(Map<String, String> original, String key, String value) {
        original.put(key, System.setProperty(key, value));
    }

    @IBMMQConnectionOptions(value = "reset-connection", queueManager = "QM1", user = "app")
    public static class Connection {}

    @IBMMQQueueDefinition(value = "reset-queue",
            options = @IBMMQQueueOptions(worker = true, transacted = true, receiveTimeoutMs = 200))
    public static class Handler implements IBMMQConsumer {
        @Override
        public void consume(Message message) {
            try {
                RECEIVED.offer(message.getBody(String.class));
            } catch (JMSException error) {
                throw new IllegalStateException(error);
            }
        }
    }

    public static class Index implements IGuiceDiscovery<Index> {
        @Override
        public List<Class<?>> classes() {
            return Boolean.getBoolean(ENABLED) ? List.of(Connection.class, Handler.class) : List.of();
        }
    }
}
