package io.github.abdulmalikalayande.beacon.core.poller;

import io.github.abdulmalikalayande.beacon.api.dto.DeliveryTask;
import io.github.abdulmalikalayande.beacon.api.enums.NotificationChannel;
import io.github.abdulmalikalayande.beacon.api.enums.NotificationPriority;
import io.github.abdulmalikalayande.beacon.api.enums.NotificationType;
import io.github.abdulmalikalayande.beacon.core.delivery.DeliveryHandler;
import io.github.abdulmalikalayande.beacon.core.expansion.RequestExpander;
import io.github.abdulmalikalayande.beacon.core.queue.ClaimedTask;
import io.github.abdulmalikalayande.beacon.core.queue.DatabaseNotificationQueue;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * One round at a time, called by hand, with the queue and the expander mocked. Deliveries run on
 * their own threads, so most tests stop the poller first, which waits for them.
 */
@ExtendWith(OutputCaptureExtension.class)
@DisplayName("QueuePoller")
class QueuePollerTest {

	private static final Duration IDLE = Duration.ofSeconds(2);
	private static final Duration BUSY = Duration.ofMillis(100);
	private static final Duration STUCK = Duration.ofMinutes(5);

	private final DatabaseNotificationQueue queue = mock(DatabaseNotificationQueue.class);
	private final RequestExpander expander = mock(RequestExpander.class);
	private final Queue<DeliveryTask> delivered = new ConcurrentLinkedQueue<>();
	private final CountDownLatch release = new CountDownLatch(1);
	private final AtomicLong nanoTime = new AtomicLong();
	private QueuePoller poller;

	@BeforeEach
	void setUp() {
		when(queue.refreshClaim(any())).thenReturn(true);
		poller = opened(3, delivered::add);
	}

	@AfterEach
	void tearDown() {
		release.countDown();
		poller.stop();
	}

	// ---- one round ----

	@Test
	@DisplayName("a round hands every claimed task to the handler")
	void everyClaimedTaskReachesTheHandler() {
		List<ClaimedTask> claimed = claimed(3);
		when(queue.claim(3)).thenReturn(claimed);

		poller.round();
		poller.stop();

		assertThat(delivered).containsExactlyInAnyOrderElementsOf(claimed.stream().map(ClaimedTask::task).toList());
	}

	@Test
	@DisplayName("a round with nothing ready does not call the handler")
	void nothingReady_handlerIsNotCalled() {
		poller.round();
		poller.stop();

		assertThat(delivered).isEmpty();
		verify(queue).claim(3);
	}

	@Test
	@DisplayName("a round recovers, then expands, then claims, so a new request can go out in the same round")
	void stepsRunInOrder() {
		poller.round();

		InOrder steps = inOrder(queue, expander);
		steps.verify(queue).recoverStuck(STUCK);
		steps.verify(expander).expandReady(anyInt());
		steps.verify(queue).claim(3);
	}

	@Test
	@DisplayName("a task that another server has taken in the meantime is not delivered")
	void lostClaim_isNotDelivered() {
		List<ClaimedTask> claimed = claimed(2);
		when(queue.claim(3)).thenReturn(claimed);
		when(queue.refreshClaim(claimed.get(0))).thenReturn(false);

		poller.round();
		poller.stop();

		assertThat(delivered).containsExactly(claimed.get(1).task());
	}

	// ---- only what can start at once ----

	@Test
	@DisplayName("it claims only as many tasks as it has free delivery threads, and none while all are busy")
	void claimsOnlyWhatItCanStart() {
		QueuePoller busyPoller = opened(2, task -> { awaitRelease(); delivered.add(task); });
		List<ClaimedTask> one = claimed(1);
		when(queue.claim(2)).thenReturn(one).thenReturn(List.of());
		when(queue.claim(1)).thenReturn(claimed(1));

		busyPoller.round();
		busyPoller.round();
		clearInvocations(queue);
		busyPoller.round();

		verify(queue, never()).claim(anyInt());

		release.countDown();
		await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> {
			busyPoller.round();
			verify(queue).claim(2);
		});
		busyPoller.stop();
		assertThat(delivered).hasSize(2);
	}

	// ---- expanding ----

	@Test
	@DisplayName("a round expands at most the configured number of requests")
	void expandingStopsAtTheBatchSize() {
		when(expander.expandReady(1)).thenReturn(1);

		poller.round();

		verify(expander, times(4)).expandReady(1);
	}

	@Test
	@DisplayName("slow user lookups cannot hold up deliveries: expanding stops when its time is used up")
	void expandingStopsWhenItsTimeIsUp() {
		when(expander.expandReady(1)).thenAnswer(slowLookup -> {
			nanoTime.addAndGet(Duration.ofMillis(1500).toNanos());
			return 1;
		});

		poller.round();

		verify(expander, times(2)).expandReady(1);
		verify(queue).claim(3);
	}

	// ---- failures ----

	@Test
	@DisplayName("if the handler fails for one task, the others are still delivered and its thread is free again")
	void failingHandler_doesNotStopTheOthers() {
		List<ClaimedTask> claimed = claimed(3);
		QueuePoller failing = opened(3, task -> {
			if (task.equals(claimed.get(0).task())) throw new IllegalStateException("provider said no");
			if (task.equals(claimed.get(1).task())) throw new NoClassDefFoundError("a missing provider library");
			delivered.add(task);
		});
		when(queue.claim(3)).thenReturn(claimed).thenReturn(List.of());

		failing.round();
		await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> {
			clearInvocations(queue);
			failing.round();
			verify(queue).claim(3);
		});
		failing.stop();

		assertThat(delivered).containsExactly(claimed.get(2).task());
	}

	@Test
	@DisplayName("a step that fails does not stop the steps after it")
	void failingStep_doesNotStopTheNextOnes() {
		when(queue.recoverStuck(STUCK)).thenThrow(new IllegalStateException("database is down"));
		when(expander.expandReady(anyInt())).thenThrow(new IllegalStateException("database is down"));
		when(queue.claim(3)).thenReturn(claimed(1));

		poller.round();
		poller.stop();

		assertThat(delivered).hasSize(1);
	}

	@Test
	@DisplayName("a round never throws, whatever fails, and the next round works again")
	void roundNeverThrows() {
		when(queue.claim(3)).thenThrow(new StackOverflowError()).thenThrow(new IllegalStateException("database is down"))
				.thenReturn(claimed(1));

		assertThatCode(() -> { poller.round(); poller.round(); poller.round(); }).doesNotThrowAnyException();
		poller.stop();

		assertThat(delivered).hasSize(1);
	}

	@Test
	@DisplayName("the logs name the task and the kind of failure, but not the message, which may hold personal data")
	void failuresAreLoggedWithoutTheirMessage(CapturedOutput output) {
		List<ClaimedTask> claimed = claimed(1);
		QueuePoller failing = opened(3, task -> { throw new IllegalStateException("bad number +2348012345678"); });
		when(queue.claim(3)).thenReturn(claimed);

		failing.round();
		failing.stop();

		assertThat(output.getAll()).contains(claimed.get(0).task().taskId().toString(), "IllegalStateException")
				.doesNotContain("+2348012345678").doesNotContain("secret-key").doesNotContain("user-1");
	}

	// ---- pace ----

	@Test
	@DisplayName("it waits 2 seconds when there was nothing to do")
	void idleRound_waitsLong() {
		poller.round();

		assertThat(poller.delayToNextRound()).isEqualTo(IDLE);
	}

	@Test
	@DisplayName("it goes on almost at once after claiming or expanding something")
	void busyRound_waitsBriefly() {
		when(queue.claim(3)).thenReturn(claimed(1)).thenReturn(List.of());
		poller.round();
		assertThat(poller.delayToNextRound()).isEqualTo(BUSY);

		when(expander.expandReady(1)).thenReturn(1);
		poller.round();
		assertThat(poller.delayToNextRound()).isEqualTo(BUSY);
	}

	@Test
	@DisplayName("it looks again soon while all threads are busy, because more tasks may be waiting")
	void allThreadsBusy_waitsBriefly() {
		QueuePoller full = opened(1, task -> awaitRelease());
		when(queue.claim(1)).thenReturn(claimed(1));
		full.round();
		full.round();

		assertThat(full.delayToNextRound()).isEqualTo(BUSY);
		release.countDown();
		full.stop();
	}

	@Test
	@DisplayName("after a failure it waits 2 seconds, so a database that is down is not hammered")
	void failedRound_waitsLong() {
		when(queue.claim(3)).thenReturn(claimed(1));
		when(expander.expandReady(anyInt())).thenThrow(new IllegalStateException("database is down"));

		poller.round();

		assertThat(poller.delayToNextRound()).isEqualTo(IDLE);
	}

	// ---- stopping ----

	@Test
	@DisplayName("once stopped, it touches neither the queue nor the requests")
	void stopped_doesNothingMore() {
		poller.stop();

		poller.round();

		assertThat(poller.isRunning()).isFalse();
		verifyNoInteractions(queue, expander);
	}

	@Test
	@DisplayName("if it is stopped in the middle of a round, it claims nothing more")
	void stoppedDuringARound_claimsNothing() {
		when(expander.expandReady(1)).thenAnswer(stoppedMeanwhile -> {
			poller.stop();
			return 1;
		});

		poller.round();

		verify(expander, times(1)).expandReady(1);
		verify(queue, never()).claim(anyInt());
	}

	@Test
	@DisplayName("stopping waits for a delivery that is still running")
	void stop_waitsForRunningDeliveries() throws InterruptedException {
		CountDownLatch deliveryStarted = new CountDownLatch(1);
		QueuePoller slow = opened(1, task -> {
			deliveryStarted.countDown();
			awaitRelease();
			delivered.add(task);
		});
		when(queue.claim(1)).thenReturn(claimed(1));
		slow.round();
		assertThat(deliveryStarted.await(20, TimeUnit.SECONDS)).isTrue();

		Thread finishesOnceStopping = Thread.ofPlatform().start(() -> {
			await().atMost(Duration.ofSeconds(20)).until(() -> !slow.isRunning());
			release.countDown();
		});
		slow.stop();

		assertThat(delivered).hasSize(1);
		finishesOnceStopping.join(20_000);
	}

	@Test
	@DisplayName("stopping gives up on a delivery that hangs, so it cannot block the application's shutdown")
	void stop_givesUpOnAHangingDelivery() throws InterruptedException {
		CountDownLatch deliveryStarted = new CountDownLatch(1);
		QueuePoller hanging = new QueuePoller(queue, expander, task -> {
			deliveryStarted.countDown();
			awaitRelease();
			delivered.add(task);
		}, settings(1, Duration.ofMillis(50)), nanoTime::get);
		hanging.open();
		when(queue.claim(1)).thenReturn(claimed(1));
		hanging.round();
		assertThat(deliveryStarted.await(20, TimeUnit.SECONDS)).isTrue();

		assertTimeoutPreemptively(Duration.ofSeconds(20), () -> hanging.stop());

		assertThat(delivered).isEmpty();
	}

	@Test
	@DisplayName("it can be started again after a stop")
	void canBeStartedAgain() {
		poller.stop();
		poller.open();
		when(queue.claim(3)).thenReturn(claimed(1));

		poller.round();
		poller.stop();

		assertThat(delivered).hasSize(1);
	}

	@Test
	@DisplayName("starting or stopping twice does no harm")
	void startingOrStoppingTwice_isHarmless() {
		assertThatCode(() -> {
			poller.stop();
			poller.stop();
			poller.start();
			poller.start();
			assertThat(poller.isRunning()).isTrue();
			poller.stop();
		}).doesNotThrowAnyException();
		assertThat(poller.isRunning()).isFalse();
	}

	// ---- settings ----

	@Test
	@DisplayName("settings that cannot work are rejected at startup")
	void badSettings_areRejected() {
		Duration ok = Duration.ofSeconds(1);
		assertThatCode(PollerSettings::defaults).doesNotThrowAnyException();
		assertThatThrownBy(() -> new PollerSettings(Duration.ZERO, ok, 1, ok, 1, ok, ok)).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> new PollerSettings(ok, ok, 0, ok, 1, ok, ok)).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> new PollerSettings(ok, ok, 1, ok, 0, ok, ok)).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> new PollerSettings(ok, ok, 1, ok, 1, Duration.ofSeconds(-1), ok)).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> new PollerSettings(ok, ok, 1, ok, 1, ok, null)).isInstanceOf(IllegalArgumentException.class);
	}

	// ---- helpers ----

	private QueuePoller opened(int threads, DeliveryHandler handler) {
		QueuePoller opened = new QueuePoller(queue, expander, handler, settings(threads, Duration.ofSeconds(30)), nanoTime::get);
		opened.open();
		return opened;
	}

	private static PollerSettings settings(int threads, Duration shutdownTimeout) {
		return new PollerSettings(IDLE, BUSY, 4, Duration.ofSeconds(2), threads, STUCK, shutdownTimeout);
	}

	private void awaitRelease() {
		try {
			release.await(60, TimeUnit.SECONDS);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}

	private static List<ClaimedTask> claimed(int count) {
		UUID claimId = UUID.randomUUID();
		Instant time = Instant.parse("2026-05-31T03:00:00Z");
		return IntStream.range(0, count).mapToObj(i -> new ClaimedTask(claimId,
				new DeliveryTask(UUID.randomUUID(), UUID.randomUUID(), "secret-key", "user-1", NotificationChannel.SMS,
						NotificationType.OTP, NotificationPriority.HIGH, null, 0, time, time))).toList();
	}
}
