package com.guicedee.ibmmq.implementations;

import com.google.common.base.Strings;
import com.google.inject.Key;
import com.google.inject.name.Names;
import com.guicedee.client.IGuiceContext;
import com.guicedee.client.services.lifecycle.IGuicePreStartup;
import com.guicedee.client.utils.ClassLoading;
import com.guicedee.client.utils.Discovery;
import com.guicedee.ibmmq.*;
import com.guicedee.vertx.spi.VertXPreStartup;
import io.github.classgraph.ClassInfo;
import io.github.classgraph.ClassInfoList;
import io.github.classgraph.ScanResult;
import io.vertx.core.Future;
import jakarta.inject.Named;
import lombok.Getter;
import lombok.extern.log4j.Log4j2;

import java.lang.annotation.Annotation;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Pre-startup scanner that discovers IBM MQ annotations and registers
 * queues, consumers, and publishers for later binding.
 */
@Log4j2
public class IBMMQPreStartup implements IGuicePreStartup<IBMMQPreStartup> {
    /**
     * Package-level connection options.
     */
    @Getter
    private static final Map<String, List<IBMMQConnectionOptions>> packageConnections = new TreeMap<>();

    /**
     * Queue consumer definitions keyed by queue name.
     */
    @Getter
    private static final Map<String, IBMMQQueueDefinition> queueConsumerDefinitions = new HashMap<>();

    /**
     * Consumer classes keyed by queue name.
     */
    @Getter
    private static final Map<String, Class<? extends IBMMQConsumer>> queueConsumerClass = new HashMap<>();

    /**
     * Consumer Guice keys keyed by queue name.
     */
    @Getter
    private static final Map<String, Key<?>> queueConsumerKeys = new HashMap<>();

    /**
     * Queue publisher definitions keyed by queue name.
     */
    @Getter
    private static final Map<String, IBMMQQueueDefinition> queuePublisherDefinitions = new HashMap<>();

    /**
     * Publisher Guice keys keyed by queue name.
     */
    @Getter
    private static final Map<String, Key<?>> queuePublisherKeys = new HashMap<>();

    /**
     * Maps queue name to connection name.
     */
    @Getter
    private static final Map<String, String> queueConnectionNames = new HashMap<>();

    /**
     * Maps package name to connection name.
     */
    @Getter
    private static final Map<String, String> packageConnectionNames = new HashMap<>();

    static void clearDiscovery() {
        packageConnections.clear();
        queueConsumerDefinitions.clear();
        queueConsumerClass.clear();
        queueConsumerKeys.clear();
        queuePublisherDefinitions.clear();
        queuePublisherKeys.clear();
        queueConnectionNames.clear();
        packageConnectionNames.clear();
    }

    @Override
    public List<Future<Boolean>> onStartup() {
        return List.of(VertXPreStartup.getVertx().executeBlocking(() -> {
            Set<Class<?>> completedConsumers = new HashSet<>();
            if (Discovery.isSpiOnly()) {
                processRegisteredConnections(completedConsumers);
            } else {
                processConnections(IGuiceContext.instance().getScanResult(), completedConsumers);
            }
            return true;
        }));
    }

    private void processRegisteredConnections(Set<Class<?>> completedConsumers) {
        for (Class<?> type : Discovery.annotatedClasses(IBMMQConnectionOptions.class)) {
            if (!type.getSimpleName().equals("package-info")) {
                registerConnection(type.getPackageName(), type.getAnnotation(IBMMQConnectionOptions.class),
                        completedConsumers);
            }
        }
        for (Package source : Discovery.registeredPackages()) {
            var connection = source.getAnnotation(IBMMQConnectionOptions.class);
            if (connection != null) {
                registerConnection(source.getName(), connection, completedConsumers);
            }
        }
    }

    private void registerConnection(String packageName, IBMMQConnectionOptions annotation,
                                    Set<Class<?>> completedConsumers) {
        var connection = wrapConnectionOptions(annotation.value(), annotation);
        String name = connection.value();
        packageConnections.computeIfAbsent(packageName, ignored -> new ArrayList<>()).add(connection);
        packageConnectionNames.put(packageName, name);
        var packageClasses = Discovery.registeredClasses().stream()
                .filter(type -> type.getPackageName().equals(packageName)
                        || type.getPackageName().startsWith(packageName + "."))
                .toList();
        for (Class<?> type : packageClasses) {
            if (IBMMQConsumer.class.isAssignableFrom(type) && type.isAnnotationPresent(IBMMQQueueDefinition.class)) {
                registerConsumer(type.asSubclass(IBMMQConsumer.class), name, completedConsumers);
            }
        }
        for (Class<?> type : packageClasses) {
            registerFieldPublishers(type, name);
        }
    }

    private void processConnections(ScanResult scanResult, Set<Class<?>> completedConsumers) {
        // Check classes annotated with @IBMMQConnectionOptions
        ClassInfoList connectionClasses = scanResult.getClassesWithAnnotation(IBMMQConnectionOptions.class);
        connectionClasses.stream()
                .distinct()
                .forEach(ci -> processConnection(scanResult, ci, completedConsumers, false));
        connectionClasses.stream()
                .distinct()
                .forEach(ci -> processConnection(scanResult, ci, completedConsumers, true));

        // Check package-info annotations
        var packageInfoList = scanResult.getPackageInfo();
        if (packageInfoList != null) {
            for (var pkgInfo : packageInfoList) {
                try {
                    Class<?> pkgClass = Class.forName(pkgInfo.getName() + ".package-info");
                    var ann = pkgClass.getAnnotation(IBMMQConnectionOptions.class);
                    if (ann != null) {
                        log.debug("Found @IBMMQConnectionOptions on package: {}", pkgInfo.getName());
                        IBMMQConnectionOptions wrapped = wrapConnectionOptions(ann.value(), ann);
                        String connectionName = wrapped.value();
                        packageConnections
                                .computeIfAbsent(pkgInfo.getName(), k -> new ArrayList<>())
                                .add(wrapped);
                        packageConnectionNames.put(pkgInfo.getName(), connectionName);

                        // Process consumers and publishers in this package
                        var classInfos = pkgInfo.getClassInfoRecursive();
                        processConsumers(classInfos, connectionName, completedConsumers);
                        processPublishers(classInfos, connectionName);
                    }
                } catch (ClassNotFoundException ignored) {
                }
            }
        }
    }

    private void processConnection(
            ScanResult scanResult, ClassInfo classInfo, Set<Class<?>> completedConsumers, boolean publishers) {
        log.debug("Found IBM MQ Connection - {}", classInfo.getName());

        var connectionAnnotation = ClassLoading.loadClass(classInfo).getAnnotation(IBMMQConnectionOptions.class);
        IBMMQConnectionOptions wrapped = wrapConnectionOptions(connectionAnnotation.value(), connectionAnnotation);
        String connectionName = wrapped.value();
        packageConnections
                .computeIfAbsent(classInfo.getPackageName(), k -> new ArrayList<>())
                .add(wrapped);
        packageConnectionNames.put(classInfo.getPackageName(), connectionName);

        var classInfos = scanResult.getPackageInfo(classInfo.getPackageName()).getClassInfoRecursive();

        if (!publishers) {
            processConsumers(classInfos, connectionName, completedConsumers);
        } else {
            processPublishers(classInfos, connectionName);
        }
    }

    @SuppressWarnings("unchecked")
    private void processConsumers(List<ClassInfo> classInfos, String connectionName, Set<Class<?>> completedConsumers) {
        var consumers = classInfos.stream()
                .filter(info -> info.hasAnnotation(IBMMQQueueDefinition.class))
                .filter(info -> info.implementsInterface(IBMMQConsumer.class))
                .distinct()
                .toList();

        for (ClassInfo consumerClassInfo : consumers) {
            Class<? extends IBMMQConsumer> consumerClass =
                    (Class<? extends IBMMQConsumer>) ClassLoading.loadClass(consumerClassInfo);
            registerConsumer(consumerClass, connectionName, completedConsumers);
        }
    }

    private void registerConsumer(Class<? extends IBMMQConsumer> consumerClass, String connectionName,
                                  Set<Class<?>> completedConsumers) {
        if (!completedConsumers.add(consumerClass)) return;
        var queueDef = consumerClass.getAnnotation(IBMMQQueueDefinition.class);
        IBMMQQueueDefinition wrappedDef = wrapQueueDefinition(queueDef);
        String queueName = wrappedDef.value();
        queueConsumerDefinitions.put(queueName, wrappedDef);
        queueConsumerClass.put(queueName, consumerClass);
        queueConsumerKeys.put(queueName, Key.get(consumerClass, Names.named(queueName)));
        registerPublisher(queueName, connectionName, wrappedDef);
        log.debug("Found IBM MQ Consumer - {} - {}", queueName, connectionName);
    }

    private void processPublishers(List<ClassInfo> classInfos, String connectionName) {
        classInfos.stream()
                .filter(info -> info.hasDeclaredFieldAnnotation(IBMMQQueueDefinition.class)
                        || info.getFieldInfo().stream()
                                .anyMatch(a -> a.getTypeSignatureOrTypeDescriptor()
                                        .toString()
                                        .equals("com.guicedee.ibmmq.IBMMQPublisher")))
                .forEach(publisherClassInfo -> registerFieldPublishers(ClassLoading.loadClass(publisherClassInfo),
                        connectionName));
    }

    private void registerFieldPublishers(Class<?> publisherClass, String connectionName) {
        var fields = getPublisherFields(publisherClass);
        for (Field field : fields) {
            String queueName = getQueueNameFromField(field, publisherClass);
            if (queueName != null && !queuePublisherDefinitions.containsKey(queueName)) {
                var queueDef = field.getAnnotation(IBMMQQueueDefinition.class);
                IBMMQQueueDefinition wrappedDef =
                        queueDef != null ? wrapQueueDefinition(queueDef) : createDefaultQueueDefinition(queueName);
                registerPublisher(queueName, connectionName, wrappedDef);
                log.debug("Found IBM MQ Publisher - {} - {}", queueName, connectionName);
            }
        }
    }

    private void registerPublisher(String queueName, String connectionName, IBMMQQueueDefinition wrappedDef) {
        queuePublisherDefinitions.putIfAbsent(queueName, wrappedDef);
        queuePublisherKeys.putIfAbsent(queueName, Key.get(IBMMQPublisher.class, Names.named(queueName)));
        queueConnectionNames.putIfAbsent(
                queueName,
                wrappedDef.connection().isEmpty() || wrappedDef.connection().equals("default")
                        ? connectionName
                        : wrappedDef.connection());
    }

    private String getQueueNameFromField(Field field, Class<?> publisherClass) {
        if (field.isAnnotationPresent(Named.class)) {
            return field.getAnnotation(Named.class).value();
        } else if (field.isAnnotationPresent(com.google.inject.name.Named.class)) {
            return field.getAnnotation(com.google.inject.name.Named.class).value();
        } else {
            var queueDef = publisherClass.getAnnotation(IBMMQQueueDefinition.class);
            return queueDef != null ? queueDef.value() : null;
        }
    }

    private List<Field> getPublisherFields(Class<?> clazz) {
        return Arrays.stream(clazz.getDeclaredFields())
                .filter(field -> !Modifier.isFinal(field.getModifiers()) && !Modifier.isStatic(field.getModifiers()))
                .filter(field -> {
                    boolean hasInject = field.isAnnotationPresent(com.google.inject.Inject.class)
                            || field.isAnnotationPresent(jakarta.inject.Inject.class);
                    boolean hasNamed = field.isAnnotationPresent(Named.class)
                            || field.isAnnotationPresent(com.google.inject.name.Named.class);
                    return hasInject && hasNamed && field.getType().equals(IBMMQPublisher.class);
                })
                .collect(Collectors.toList());
    }

    private IBMMQQueueDefinition createDefaultQueueDefinition(String queueName) {
        return new IBMMQQueueDefinition() {
            @Override
            public Class<? extends Annotation> annotationType() {
                return IBMMQQueueDefinition.class;
            }

            @Override
            public String value() {
                return envForName(queueName, "QUEUE_NAME", queueName);
            }

            @Override
            public IBMMQQueueOptions options() {
                return new IBMMQQueueOptionsDefault();
            }

            @Override
            public String connection() {
                return "default";
            }
        };
    }

    private IBMMQQueueDefinition wrapQueueDefinition(IBMMQQueueDefinition def) {
        if (def == null) return null;
        String rawName = def.value();
        return new IBMMQQueueDefinition() {
            @Override
            public Class<? extends Annotation> annotationType() {
                return IBMMQQueueDefinition.class;
            }

            @Override
            public String value() {
                return envForName(rawName, "QUEUE_NAME", def.value());
            }

            @Override
            public IBMMQQueueOptions options() {
                return wrapQueueOptions(rawName, def.options());
            }

            @Override
            public String connection() {
                return envForName(rawName, "QUEUE_CONNECTION", def.connection());
            }
        };
    }

    private IBMMQQueueOptions wrapQueueOptions(String queueName, IBMMQQueueOptions options) {
        if (options == null) return null;
        return new IBMMQQueueOptions() {
            @Override
            public Class<? extends Annotation> annotationType() {
                return IBMMQQueueOptions.class;
            }

            @Override
            public boolean autoAck() {
                return Boolean.parseBoolean(envForName(queueName, "QUEUE_AUTO_ACK", String.valueOf(options.autoAck())));
            }

            @Override
            public boolean worker() {
                return Boolean.parseBoolean(envForName(queueName, "QUEUE_WORKER", String.valueOf(options.worker())));
            }

            @Override
            public int consumerCount() {
                return Integer.parseInt(
                        envForName(queueName, "QUEUE_CONSUMER_COUNT", String.valueOf(options.consumerCount())));
            }

            @Override
            public boolean transacted() {
                return Boolean.parseBoolean(
                        envForName(queueName, "QUEUE_TRANSACTED", String.valueOf(options.transacted())));
            }

            @Override
            public boolean autobind() {
                return Boolean.parseBoolean(
                        envForName(queueName, "QUEUE_AUTOBIND", String.valueOf(options.autobind())));
            }

            @Override
            public long receiveTimeoutMs() {
                return Long.parseLong(
                        envForName(queueName, "QUEUE_RECEIVE_TIMEOUT_MS", String.valueOf(options.receiveTimeoutMs())));
            }

            @Override
            public boolean topic() {
                return Boolean.parseBoolean(envForName(queueName, "QUEUE_TOPIC", String.valueOf(options.topic())));
            }

            @Override
            public String durableSubscription() {
                return envForName(queueName, "QUEUE_DURABLE_SUBSCRIPTION", options.durableSubscription());
            }

            @Override
            public String messageSelector() {
                return envForName(queueName, "QUEUE_MESSAGE_SELECTOR", options.messageSelector());
            }

            @Override
            public int persistence() {
                return Integer.parseInt(
                        envForName(queueName, "QUEUE_PERSISTENCE", String.valueOf(options.persistence())));
            }

            @Override
            public int priority() {
                return Integer.parseInt(envForName(queueName, "QUEUE_PRIORITY", String.valueOf(options.priority())));
            }

            @Override
            public long timeToLive() {
                return Long.parseLong(
                        envForName(queueName, "QUEUE_TIME_TO_LIVE", String.valueOf(options.timeToLive())));
            }
        };
    }

    private IBMMQConnectionOptions wrapConnectionOptions(String connectionName, IBMMQConnectionOptions ann) {
        return new IBMMQConnectionOptions() {
            @Override
            public Class<? extends Annotation> annotationType() {
                return IBMMQConnectionOptions.class;
            }

            @Override
            public String value() {
                return envForName(connectionName, "CONNECTION_NAME", ann.value());
            }

            @Override
            public String host() {
                return envForName(connectionName, "HOST", ann.host());
            }

            @Override
            public int port() {
                return Integer.parseInt(envForName(connectionName, "PORT", String.valueOf(ann.port())));
            }

            @Override
            public String queueManager() {
                return envForName(connectionName, "QUEUE_MANAGER", ann.queueManager());
            }

            @Override
            public String channel() {
                return envForName(connectionName, "CHANNEL", ann.channel());
            }

            @Override
            public String user() {
                return envForName(connectionName, "USER", ann.user());
            }

            @Override
            public String password() {
                return envForName(connectionName, "PASSWORD", ann.password());
            }

            @Override
            public String applicationName() {
                return envForName(connectionName, "APPLICATION_NAME", ann.applicationName());
            }

            @Override
            public String transportType() {
                return envForName(connectionName, "TRANSPORT_TYPE", ann.transportType());
            }

            @Override
            public boolean sslEnabled() {
                return Boolean.parseBoolean(
                        envForName(connectionName, "SSL_ENABLED", String.valueOf(ann.sslEnabled())));
            }

            @Override
            public String sslCipherSuite() {
                return envForName(connectionName, "SSL_CIPHER_SUITE", ann.sslCipherSuite());
            }

            @Override
            public String sslPeerName() {
                return envForName(connectionName, "SSL_PEER_NAME", ann.sslPeerName());
            }

            @Override
            public int connectionTimeout() {
                return Integer.parseInt(
                        envForName(connectionName, "CONNECTION_TIMEOUT", String.valueOf(ann.connectionTimeout())));
            }

            @Override
            public int ccsid() {
                return Integer.parseInt(envForName(connectionName, "CCSID", String.valueOf(ann.ccsid())));
            }

            @Override
            public int reconnectAttempts() {
                return Integer.parseInt(
                        envForName(connectionName, "RECONNECT_ATTEMPTS", String.valueOf(ann.reconnectAttempts())));
            }

            @Override
            public long reconnectIntervalMs() {
                return Long.parseLong(
                        envForName(connectionName, "RECONNECT_INTERVAL_MS", String.valueOf(ann.reconnectIntervalMs())));
            }

            @Override
            public String clientId() {
                return envForName(connectionName, "CLIENT_ID", ann.clientId());
            }
        };
    }

    @Override
    public Integer sortOrder() {
        return Integer.MIN_VALUE + 80;
    }

    /**
     * Resolves an environment variable or system property scoped by name.
     * Lookup order:
     * 1. IBMMQ_{NORMALIZED_NAME}_{PROPERTY}
     * 2. IBMMQ_{PROPERTY}
     * 3. defaultValue
     */
    static String envForName(String name, String property, String defaultValue) {
        String normalizedName =
                name.toUpperCase(java.util.Locale.ROOT).replace('-', '_').replace('.', '_');
        return com.guicedee.client.Environment.getSystemPropertyOrEnvironment(
                java.util.List.of("IBMMQ_" + normalizedName + "_" + property, "IBMMQ_" + property), defaultValue);
    }
}
