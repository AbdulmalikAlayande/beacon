package io.github.abdulmalikalayande.beacon.core.poller;

import io.github.abdulmalikalayande.beacon.api.dto.DeliveryTask;
import io.github.abdulmalikalayande.beacon.api.enums.NotificationChannel;
import io.github.abdulmalikalayande.beacon.api.enums.NotificationPriority;
import io.github.abdulmalikalayande.beacon.api.enums.NotificationType;
import io.github.abdulmalikalayande.beacon.core.delivery.DeliveryResult;
import io.github.abdulmalikalayande.beacon.core.delivery.DeliveryWorker;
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
import java.util.Map;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.stream.IntStream;

import static io.github.abdulmalikalayande.beacon.api.enums.NotificationChannel.EMAIL;
import static io.github.abdulmalikalayande.beacon.api.enums.NotificationChannel.PUSH;
import static io.github.abdulmalikalayande.beacon.api.enums.NotificationChannel.SMS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeast;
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
		when(queue.claim(SMS, 3)).thenReturn(claimed);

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
		verify(queue).claim(SMS, 3);
	}

	@Test
	@DisplayName("a round recovers, then expands, then claims, so a new request can go out in the same round")
	void stepsRunInOrder() {
		poller.round();

		InOrder steps = inOrder(queue, expander);
		steps.verify(queue).recoverStuck(STUCK);
		steps.verify(expander).expandReady(anyInt());
		steps.verify(queue).claim(SMS, 3);
	}

	@Test
	@DisplayName("a task that another server has taken in the meantime is not delivered")
	void lostClaim_isNotDelivered() {
		List<ClaimedTask> claimed = claimed(2);
		when(queue.claim(SMS, 3)).thenReturn(claimed);
		when(queue.refreshClaim(claimed.get(0))).thenReturn(false);

		poller.round();
		poller.stop();

		assertThat(delivered).containsExactly(claimed.get(1).task());
	}

	// ---- what happens to a task afterwards ----

	@Test
	@DisplayName("a finished task is removed under the claim it was taken with")
	void finishedTask_isRemoved() {
		ClaimedTask task = claimed(1).getFirst();
		when(queue.claim(SMS, 3)).thenReturn(List.of(task));

		poller.round();
		poller.stop();

		verify(queue).finish(task);
		verify(queue, never()).putBack(any(), any(), anyBoolean());
	}

	@Test
	@DisplayName("a task that must be tried again is put back under its claim, for the time the worker chose")
	void unfinishedTask_isPutBack() {
		Instant later = Instant.parse("2026-05-31T03:05:00Z");
		ClaimedTask failed = claimed(1).getFirst();
		ClaimedTask notAttempted = claimed(1).getFirst();
		QueuePoller tryingAgain = new QueuePoller(queue, expander, task -> task.equals(failed.task())
				? DeliveryResult.failedAttempt(later) : DeliveryResult.notAttempted(later), settings(3, STUCK), nanoTime::get);
		tryingAgain.open();
		when(queue.claim(SMS, 3)).thenReturn(List.of(failed, notAttempted));

		tryingAgain.round();
		tryingAgain.stop();

		verify(queue).putBack(failed, later, true);
		verify(queue).putBack(notAttempted, later, false);
		verify(queue, never()).finish(any());
	}

	@Test
	@DisplayName("if the worker fails unexpectedly the task is left to the stuck timeout, as nobody knows how far it got")
	void unexpectedFailure_leavesTheTaskClaimed() {
		QueuePoller failing = opened(3, task -> { throw new IllegalStateException("unexpected"); });
		when(queue.claim(SMS, 3)).thenReturn(claimed(1));

		failing.round();
		failing.stop();

		verify(queue, never()).finish(any());
		verify(queue, never()).putBack(any(), any(), anyBoolean());
	}

	// ---- only what can start at once ----

	@Test
	@DisplayName("it claims only as many tasks as it has free delivery threads, and none while all are busy")
	void claimsOnlyWhatItCanStart() {
		QueuePoller busyPoller = opened(2, task -> { awaitRelease(); delivered.add(task); });
		List<ClaimedTask> one = claimed(1);
		when(queue.claim(SMS, 2)).thenReturn(one).thenReturn(List.of());
		when(queue.claim(SMS, 1)).thenReturn(claimed(1)).thenReturn(List.of());

		busyPoller.round();
		busyPoller.round();
		clearInvocations(queue);
		busyPoller.round();

		verify(queue, never()).claim(eq(SMS), anyInt());

		release.countDown();
		await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> {
			busyPoller.round();
			verify(queue).claim(SMS, 2);
		});
		busyPoller.stop();
		assertThat(delivered).hasSize(2);
	}

	// ---- one channel cannot stop another ----

	@Test
	@DisplayName("every channel is asked for, each with as many tasks as its own threads can take")
	void everyChannelIsClaimedSeparately() {
		poller.round();

		verify(queue).claim(SMS, 3);
		verify(queue).claim(EMAIL, 3);
		verify(queue).claim(PUSH, PollerSettings.DEFAULT_THREADS);
	}

	@Test
	@DisplayName("while one channel's deliveries hang, the others are still claimed and delivered")
	void hangingChannel_doesNotStopTheOthers() {
		QueuePoller smsHangs = opened(2, task -> {
			if (task.channel() == SMS) awaitRelease();
			delivered.add(task);
		});
		List<ClaimedTask> email = claimed(1, EMAIL);
		// Set up before the first round: delivery threads use this mock too, and changing it while they do breaks it.
		when(queue.claim(SMS, 2)).thenReturn(claimed(2));
		when(queue.claim(EMAIL, 2)).thenReturn(List.of()).thenReturn(email).thenReturn(List.of());

		smsHangs.round(); // every SMS thread is taken now
		smsHangs.round();

		await().atMost(Duration.ofSeconds(20)).until(() -> !delivered.isEmpty());
		assertThat(delivered).containsExactly(email.get(0).task());
		release.countDown();
		smsHangs.stop();
	}

	@Test
	@DisplayName("if claiming fails for one channel, the others are still claimed")
	void failingClaim_doesNotStopTheOtherChannels() {
		for (NotificationChannel channel : NotificationChannel.values()) {
			clearInvocations(queue);
			when(queue.claim(any(), anyInt())).thenAnswer(call -> {
				if (call.getArgument(0) == channel) throw new IllegalStateException("claim failed");
				return List.of();
			});

			poller.round();

			verify(queue, times(NotificationChannel.values().length)).claim(any(), anyInt());
		}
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
		verify(queue).claim(SMS, 3);
	}

	@Test
	@DisplayName("a user lookup that hangs does not stop deliveries, and no second lookup is started beside it")
	void hangingLookup_doesNotStopDeliveries() throws InterruptedException {
		CountDownLatch lookupStarted = new CountDownLatch(1);
		QueuePoller lookupHangs = new QueuePoller(queue, expander, finishing(delivered::add), new PollerSettings(IDLE, BUSY, 4,
				Duration.ofMillis(50), Map.of(SMS, 3, EMAIL, 3), STUCK, Duration.ofSeconds(30)), nanoTime::get);
		lookupHangs.open();
		when(expander.expandReady(1)).thenAnswer(hangs -> { lookupStarted.countDown(); awaitRelease(); return 0; });
		when(queue.claim(SMS, 3)).thenReturn(claimed(1)).thenReturn(List.of());

		assertTimeoutPreemptively(Duration.ofSeconds(20), lookupHangs::round);
		assertThat(lookupStarted.await(20, TimeUnit.SECONDS)).isTrue();
		assertTimeoutPreemptively(Duration.ofSeconds(20), lookupHangs::round);

		await().atMost(Duration.ofSeconds(20)).until(() -> delivered.size() == 1);
		verify(queue, times(2)).claim(EMAIL, 3);
		verify(expander, times(1)).expandReady(1);

		release.countDown();
		await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> {
			lookupHangs.round();
			verify(expander, atLeast(2)).expandReady(1);
		});
		lookupHangs.stop();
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
		when(queue.claim(SMS, 3)).thenReturn(claimed).thenReturn(List.of());

		failing.round();
		await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> {
			clearInvocations(queue);
			failing.round();
			verify(queue).claim(SMS, 3);
		});
		failing.stop();

		assertThat(delivered).containsExactly(claimed.get(2).task());
	}

	@Test
	@DisplayName("a step that fails does not stop the steps after it")
	void failingStep_doesNotStopTheNextOnes() {
		when(queue.recoverStuck(STUCK)).thenThrow(new IllegalStateException("database is down"));
		when(expander.expandReady(anyInt())).thenThrow(new IllegalStateException("database is down"));
		when(queue.claim(SMS, 3)).thenReturn(claimed(1));

		poller.round();
		poller.stop();

		assertThat(delivered).hasSize(1);
	}

	@Test
	@DisplayName("a round never throws, whatever fails, and the next round works again")
	void roundNeverThrows() {
		when(queue.claim(SMS, 3)).thenThrow(new StackOverflowError()).thenThrow(new IllegalStateException("database is down"))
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
		when(queue.claim(SMS, 3)).thenReturn(claimed);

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
		when(queue.claim(SMS, 3)).thenReturn(claimed(1)).thenReturn(List.of());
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
		when(queue.claim(SMS, 1)).thenReturn(claimed(1));
		full.round();
		full.round();

		assertThat(full.delayToNextRound()).isEqualTo(BUSY);
		release.countDown();
		full.stop();
	}

	@Test
	@DisplayName("after a failure it waits 2 seconds, so a database that is down is not hammered")
	void failedRound_waitsLong() {
		when(queue.claim(SMS, 3)).thenReturn(claimed(1));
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
			Thread.ofPlatform().start(() -> poller.stop());
			await().atMost(Duration.ofSeconds(20)).until(() -> !poller.isRunning());
			return 1;
		});

		poller.round();

		verify(expander, times(1)).expandReady(1);
		verify(queue, never()).claim(any(), anyInt());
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
		when(queue.claim(SMS, 1)).thenReturn(claimed(1));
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
		QueuePoller hanging = new QueuePoller(queue, expander, finishing(task -> {
			deliveryStarted.countDown();
			awaitRelease();
			delivered.add(task);
		}), settings(1, Duration.ofMillis(50)), nanoTime::get);
		hanging.open();
		when(queue.claim(SMS, 1)).thenReturn(claimed(1));
		hanging.round();
		assertThat(deliveryStarted.await(20, TimeUnit.SECONDS)).isTrue();

		assertTimeoutPreemptively(Duration.ofSeconds(20), () -> hanging.stop());

		assertThat(delivered).isEmpty();
	}

	@Test
	@DisplayName("a delivery that outlives a stop still counts after a restart, so the limit is never passed")
	void restart_countsDeliveriesThatAreStillRunning() throws InterruptedException {
		CountDownLatch deliveryStarted = new CountDownLatch(1);
		QueuePoller restarted = new QueuePoller(queue, expander, finishing(task -> {
			deliveryStarted.countDown();
			awaitRelease();
			delivered.add(task);
		}), settings(1, Duration.ofMillis(50)), nanoTime::get);
		when(queue.claim(SMS, 1)).thenReturn(claimed(1)).thenReturn(List.of());
		restarted.open();
		restarted.round();
		assertThat(deliveryStarted.await(20, TimeUnit.SECONDS)).isTrue();
		restarted.stop();

		restarted.open();
		restarted.round();

		verify(queue, times(1)).claim(SMS, 1);
		release.countDown();
		await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> {
			restarted.round();
			verify(queue, atLeast(2)).claim(SMS, 1);
		});
		restarted.stop();
		assertThat(delivered).hasSize(1);
	}

	@Test
	@DisplayName("after a restart requests are expanded again, even if a lookup from before it still hangs")
	void restart_expandsAgainDespiteAHangingLookup() throws InterruptedException {
		CountDownLatch lookupStarted = new CountDownLatch(1);
		CountDownLatch expandedAfterRestart = new CountDownLatch(1);
		when(expander.expandReady(1)).thenAnswer(hangs -> {
			lookupStarted.countDown();
			awaitRelease();
			return 0;
		}).thenAnswer(works -> {
			expandedAfterRestart.countDown();
			return 0;
		});
		QueuePoller restarted = new QueuePoller(queue, expander, finishing(delivered::add), new PollerSettings(IDLE, BUSY, 4,
				Duration.ofMillis(50), Map.of(), STUCK, Duration.ofMillis(50)), nanoTime::get);
		restarted.open();
		restarted.round();
		assertThat(lookupStarted.await(20, TimeUnit.SECONDS)).isTrue();
		restarted.stop();

		restarted.open();
		restarted.round();

		assertThat(expandedAfterRestart.await(20, TimeUnit.SECONDS)).isTrue();
		release.countDown();
		restarted.stop();
	}

	@Test
	@DisplayName("it can be started again after a stop")
	void canBeStartedAgain() {
		poller.stop();
		poller.open();
		when(queue.claim(SMS, 3)).thenReturn(claimed(1));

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
		Map<NotificationChannel, Integer> one = Map.of(SMS, 1);
		assertThatCode(PollerSettings::defaults).doesNotThrowAnyException();
		assertThatThrownBy(() -> new PollerSettings(Duration.ZERO, ok, 1, ok, one, ok, ok)).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> new PollerSettings(ok, ok, 0, ok, one, ok, ok)).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> new PollerSettings(ok, ok, 1, ok, Map.of(SMS, 0), ok, ok)).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> new PollerSettings(ok, ok, 1, ok, null, ok, ok)).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> new PollerSettings(ok, ok, 1, ok, one, Duration.ofSeconds(-1), ok)).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> new PollerSettings(ok, ok, 1, ok, one, ok, null)).isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	@DisplayName("threads are set for each channel, and a channel that is left out gets the default")
	void threadsAreSetPerChannel() {
		PollerSettings settings = settings(7, STUCK);

		assertThat(settings.threadsFor(SMS)).isEqualTo(7);
		assertThat(settings.threadsFor(PUSH)).isEqualTo(PollerSettings.DEFAULT_THREADS);
	}

	// ---- helpers ----

	private QueuePoller opened(int threads, Consumer<DeliveryTask> handler) {
		QueuePoller opened = new QueuePoller(queue, expander, finishing(handler), settings(threads, Duration.ofSeconds(30)), nanoTime::get);
		opened.open();
		return opened;
	}

	/** A worker that does this and then has nothing left to do. */
	private static DeliveryWorker finishing(Consumer<DeliveryTask> action) {
		return task -> {
			action.accept(task);
			return DeliveryResult.finished();
		};
	}

	private static PollerSettings settings(int threads, Duration shutdownTimeout) {
		return new PollerSettings(IDLE, BUSY, 4, Duration.ofSeconds(2), Map.of(SMS, threads, EMAIL, threads), STUCK, shutdownTimeout);
	}

	private void awaitRelease() {
		try {
			release.await(60, TimeUnit.SECONDS);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}

	private static List<ClaimedTask> claimed(int count) {
		return claimed(count, SMS);
	}

	private static List<ClaimedTask> claimed(int count, NotificationChannel channel) {
		UUID claimId = UUID.randomUUID();
		Instant time = Instant.parse("2026-05-31T03:00:00Z");
		return IntStream.range(0, count).mapToObj(i -> new ClaimedTask(claimId,
				new DeliveryTask(UUID.randomUUID(), UUID.randomUUID(), "secret-key", "user-1", channel,
						NotificationType.OTP, NotificationPriority.HIGH, null, 0, time, time))).toList();
	}
}
