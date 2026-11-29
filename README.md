# Guiced IBM MQ

Annotation-driven IBM MQ integration for GuicedEE using the IBM MQ JMS client.

## Quick Start

1. Add `guiced.net:ibmmq` dependency
2. Define a connection on `package-info.java` or any class:
   ```java
   @IBMMQConnectionOptions(
       value = "my-connection",
       host = "localhost",
       port = 1414,
       queueManager = "QM1",
       channel = "DEV.APP.SVRCONN"
   )
   package com.example.messaging;
   ```
3. Create a consumer:
   ```java
   @IBMMQQueueDefinition("DEV.QUEUE.1")
   public class OrderConsumer implements IBMMQConsumer {
       @Override
       public void consume(Message message) {
           // process message
       }
   }
   ```
4. Inject a publisher:
   ```java
   @Inject @Named("DEV.QUEUE.1")
   private IBMMQPublisher publisher;
   ```
5. Configure `module-info.java`:
   ```java
   module my.app {
       requires com.guicedee.ibmmq;
       opens my.app.messaging to com.google.guice, com.guicedee.ibmmq;
   }
   ```

## Environment Variable Overrides

Every annotation attribute can be overridden at runtime:
- `IBMMQ_{NORMALIZED_NAME}_{PROPERTY}` — name-specific override
- `IBMMQ_{PROPERTY}` — global fallback

## IBM MQ client

The integration uses IBM's `com.ibm.mq:com.ibm.mq.jakarta.client` on the JVM module path. The original client JAR is an automatic JPMS module, so run applications that use this integration on a standard JVM. IBM's [MQ program license terms](https://www.ibm.com/docs/en/ibm-mq/10.0.x?topic=information-mq-redistributable-components) apply to the IBM client.

With a broker running, build and launch the example from `GuicedEE/examples/IBMMQ/Basic`.

```sh
mvn package
java --module-path 'target/ibmmq-basic-example-2.7.0-SNAPSHOT.jar:target/libs/2.7.0-SNAPSHOT' \
  --module com.guicedee.examples.ibmmq.basic/com.guicedee.examples.ibmmq.basic.IBMMQExample
```

## License

Apache License 2.0

