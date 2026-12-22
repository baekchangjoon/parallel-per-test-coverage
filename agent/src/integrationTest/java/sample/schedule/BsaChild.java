package sample.schedule;

import io.pjacoco.agent.api.CoverageControl;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Child JVM for {@code BatchAndScheduleForkedE2E}: runs under the real {@code -javaagent} with a real
 * Spring {@code @Scheduled} job and Spring Kafka batch listeners. Each phase runs code in its own
 * class, so the parent can tell from the exec files where that phase's coverage went.
 */
public final class BsaChild {

    public static final class SerialTestWork { public static int run() { return 1; } }
    public static final class SerialSchedWork { public static int run() { return 2; } }
    public static final class ParSchedWork { public static int run() { return 3; } }
    public static final class BatchSingleWork { public static int run() { return 4; } }
    public static final class BatchMixedWork { public static int run() { return 5; } }

    // ---- a real @Scheduled job: fires on Spring's scheduler thread, every 20 ms ----
    static volatile int phase;
    static volatile CountDownLatch fired = new CountDownLatch(1);

    public static class Job {
        @Scheduled(fixedDelay = 20)
        public void tick() {
            int p = phase;
            if (p == 1) {
                SerialSchedWork.run();
                fired.countDown();
            } else if (p == 2) {
                ParSchedWork.run();
                fired.countDown();
            }
        }
    }

    @Configuration
    @EnableScheduling
    public static class Config {
        @Bean
        public Job job() { return new Job(); }
    }

    // ---- a Spring Kafka batch listener as an application writes it ----
    static volatile Runnable batchBody;

    public static final class OrdersBatchListener
            implements org.springframework.kafka.listener.BatchMessageListener<String, String> {
        @Override
        public void onMessage(List<ConsumerRecord<String, String>> data) { batchBody.run(); }
    }

    private BsaChild() {}

    private static ConsumerRecord<String, String> record(String testId) {
        ConsumerRecord<String, String> rec = new ConsumerRecord<String, String>("orders", 0, 0L, "k", "v");
        rec.headers().add("X-Test-Id", testId.getBytes(StandardCharsets.UTF_8));
        return rec;
    }

    /** Delivers a batch on a fresh "consumer" thread, the way a listener container does. */
    private static void deliver(final String... testIds) throws InterruptedException {
        Thread consumer = new Thread(new Runnable() {
            public void run() {
                List<ConsumerRecord<String, String>> batch = new ArrayList<ConsumerRecord<String, String>>();
                for (String id : testIds) batch.add(record(id));
                new OrdersBatchListener().onMessage(batch);
            }
        }, "kafka-consumer");
        consumer.start();
        consumer.join();
    }

    /** Lets the scheduler run the phase's work once, then waits for that tick to finish. */
    private static void awaitScheduledWork(int phaseToRun) throws InterruptedException {
        fired = new CountDownLatch(1);
        phase = phaseToRun;
        if (!fired.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("the scheduler did not fire");
        phase = 0;
        Thread.sleep(80);
    }

    /** A test on its own thread: active from {@code bothActive} until {@code done}. */
    private static Thread test(final String testId, final boolean coversScheduled,
                               final CyclicBarrier bothActive, final CyclicBarrier done) {
        Thread t = new Thread(new Runnable() {
            public void run() {
                try {
                    CoverageControl.activate(testId, null);
                    if (coversScheduled) CoverageControl.claimScheduled(testId);
                    bothActive.await(20, TimeUnit.SECONDS);
                    done.await(20, TimeUnit.SECONDS);
                    CoverageControl.deactivate(testId, "passed");
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            }
        }, testId);
        t.start();
        return t;
    }

    public static void main(String[] args) throws Exception {
        AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext(Config.class);
        Thread.sleep(200);

        // (1) serial: one test that covers scheduled work is active while the job runs
        CoverageControl.activate("SchedIT#serial", null);
        CoverageControl.claimScheduled("SchedIT#serial");
        SerialTestWork.run();
        awaitScheduledWork(1);
        CoverageControl.deactivate("SchedIT#serial", "passed");

        // (2) parallel: a test that covers scheduled work and one that does not are both active
        CyclicBarrier active = new CyclicBarrier(3);
        CyclicBarrier done = new CyclicBarrier(3);
        Thread claims = test("SchedIT#claims", true, active, done);
        Thread plain = test("SchedIT#plain", false, active, done);
        active.await(20, TimeUnit.SECONDS);
        awaitScheduledWork(2);
        done.await(20, TimeUnit.SECONDS);
        claims.join();
        plain.join();
        context.close();

        // (3) + (4) Kafka batches while two tests are active
        active = new CyclicBarrier(3);
        done = new CyclicBarrier(3);
        Thread a = test("KafkaIT#a", false, active, done);
        Thread b = test("KafkaIT#b", false, active, done);
        active.await(20, TimeUnit.SECONDS);
        batchBody = new Runnable() { public void run() { BatchSingleWork.run(); } };
        deliver("KafkaIT#a", "KafkaIT#a");                       // every record names test a
        batchBody = new Runnable() { public void run() { BatchMixedWork.run(); } };
        deliver("KafkaIT#a", "KafkaIT#b");                       // one poll, records of both tests
        done.await(20, TimeUnit.SECONDS);
        a.join();
        b.join();

        System.out.println("CHILD_DONE");
    }
}
