package io.github.abdulmalikalayande.beacon.core.poller;

import io.github.abdulmalikalayande.beacon.core.delivery.DeliveryHandler;
import io.github.abdulmalikalayande.beacon.core.expansion.RequestExpander;
import io.github.abdulmalikalayande.beacon.core.queue.ClaimedTask;
import io.github.abdulmalikalayande.beacon.core.queue.DatabaseNotificationQueue;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.scheduling.Trigger;
import org.springframework.scheduling.concurrent.CustomizableThreadFactory;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.IntSupplier;
import java.util.function.LongSupplier;

/**
 * Keeps the queue moving. Each round puts stuck tasks back, expands new requests, and claims tasks
 * and hands them to the {@link DeliveryHandler}. Rounds follow each other quickly while there is work
 * and slowly when there is none.
 *
 * <p>Tasks are delivered on their own threads, and only as many are claimed as can start at once. A
 * task therefore never waits inside a server while its stuck timeout runs, and an urgent one never
 * waits behind others that were claimed earlier.
 *
 * <p>Nothing that fails stops the poller: every step and every delivery is guarded on its own.
 *
 * <p>The threads belong to the poller and are not Spring beans. A scheduler bean would make Spring Boot
 * leave out the host's own, and sharing the host's would let its jobs hold up Beacon.
 *
 * <p>It starts last and stops first, while the database is still there.
 */
public class QueuePoller implements SmartLifecycle {

	private static final Logger log = LoggerFactory.getLogger(QueuePoller.class);
	/** What a step returns when it failed. */
	private static final int FAILED = -1;

	private final DatabaseNotificationQueue queue;
	private final RequestExpander expander;
	private final DeliveryHandler handler;
	private final PollerSettings settings;
	private final LongSupplier nanoTime;

	private final Object lifecycle = new Object();
	private volatile boolean running;
	private volatile boolean moreWorkLikely;
	private volatile Semaphore freeThreads;
	private volatile ExecutorService deliveries;
	private ThreadPoolTaskScheduler scheduler;

	public QueuePoller(DatabaseNotificationQueue queue, RequestExpander expander, DeliveryHandler handler, PollerSettings settings) {
		this(queue, expander, handler, settings, System::nanoTime);
	}

	/** @param nanoTime measures how long expanding takes; it is never used as the time of day */
	QueuePoller(DatabaseNotificationQueue queue, RequestExpander expander, DeliveryHandler handler, PollerSettings settings,
				LongSupplier nanoTime) {
		this.queue = queue;
		this.expander = expander;
		this.handler = handler;
		this.settings = settings;
		this.nanoTime = nanoTime;
	}

	// ---- starting and stopping ----

	@Override
	public void start() {
		synchronized (lifecycle) {
			if (running) {
				return;
			}
			open();
			scheduler = new ThreadPoolTaskScheduler();
			scheduler.setThreadNamePrefix("beacon-poller-");
			scheduler.setDaemon(true);
			scheduler.setWaitForTasksToCompleteOnShutdown(true);
			scheduler.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
			scheduler.setAwaitTerminationMillis(settings.shutdownTimeout().toMillis());
			scheduler.initialize();
			scheduler.schedule(this::round, afterThePreviousRound());
			log.info("Queue poller started with {} delivery threads", settings.deliveryThreads());
		}
	}

	/** Makes the poller ready for rounds without starting the timer, so that tests can run them one by one. */
	void open() {
		CustomizableThreadFactory threads = new CustomizableThreadFactory("beacon-delivery-");
		threads.setDaemon(true);
		freeThreads = new Semaphore(settings.deliveryThreads());
		deliveries = Executors.newFixedThreadPool(settings.deliveryThreads(), threads);
		moreWorkLikely = false;
		running = true;
	}

	/**
	 * Claims nothing more, then waits for the current round and the running deliveries. A delivery that
	 * takes too long is not interrupted, because that could cut off a message which is just being
	 * accepted. Its task is put back in the queue once its timeout has passed.
	 */
	@Override
	public void stop() {
		synchronized (lifecycle) {
			if (!running) {
				return;
			}
			running = false;
			long deadline = System.nanoTime() + settings.shutdownTimeout().toNanos();
			if (scheduler != null) {
				scheduler.shutdown();
				scheduler = null;
			}
			deliveries.shutdown();
			try {
				if (!deliveries.awaitTermination(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)) {
					log.warn("Queue poller stopped while deliveries were still running");
				}
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
		}
	}

	@Override
	public boolean isRunning() {
		return running;
	}

	private Trigger afterThePreviousRound() {
		return context -> {
			Instant previous = context.lastCompletion();
			return previous == null ? context.getClock().instant() : previous.plus(delayToNextRound());
		};
	}

	Duration delayToNextRound() {
		return moreWorkLikely ? settings.busyDelay() : settings.idleDelay();
	}

	// ---- one round ----

	void round() {
		int recovered = guarded("recovering stuck tasks", () -> queue.recoverStuck(settings.stuckTimeout()));
		int expanded = guarded("expanding requests", this::expandRequests);
		int claimed = guarded("claiming tasks", this::claimAndHandOver);

		boolean failed = recovered == FAILED || expanded == FAILED || claimed == FAILED;
		// While every thread is busy nothing can be claimed, so it is unknown whether tasks are waiting.
		moreWorkLikely = !failed && (expanded > 0 || claimed > 0 || freeThreads.availablePermits() == 0);
	}

	/**
	 * Runs one step, unless the poller has been stopped.
	 *
	 * @return what the step returned, or {@link #FAILED}
	 */
	private int guarded(String step, IntSupplier action) {
		if (!running) {
			return 0;
		}
		try {
			return action.getAsInt();
		} catch (Throwable e) { // whatever it is, it must not end the timer
			log.warn("The queue poller failed while {} ({}); it will try again", step, e.getClass().getSimpleName());
			return FAILED;
		}
	}

	private int expandRequests() {
		long startedAt = nanoTime.getAsLong();
		int expanded = 0;
		while (running && expanded < settings.expandBatchSize()
				&& nanoTime.getAsLong() - startedAt < settings.expandBudget().toNanos()
				&& expander.expandReady(1) == 1) {
			expanded++;
		}
		return expanded;
	}

	private int claimAndHandOver() {
		// Only this method takes permits, and rounds never overlap, so this many stay free.
		int free = freeThreads.availablePermits();
		if (free == 0) {
			return 0;
		}
		List<ClaimedTask> claimed = queue.claim(free);
		claimed.forEach(this::handOver);
		return claimed.size();
	}

	private void handOver(ClaimedTask claimed) {
		Semaphore threads = freeThreads;
		threads.acquireUninterruptibly();
		try {
			deliveries.execute(() -> {
				try {
					deliver(claimed);
				} finally {
					threads.release();
				}
			});
		} catch (RejectedExecutionException e) { // stopped in the meantime; the task is recovered later
			threads.release();
		}
	}

	private void deliver(ClaimedTask claimed) {
		try {
			if (!queue.refreshClaim(claimed)) {
				log.info("Delivery task {} was taken by another server, so it is not delivered here", claimed.task().taskId());
				return;
			}
			handler.deliver(claimed.task());
		} catch (Throwable e) { // one bad task must not cost a delivery thread
			// Only the type: the message comes from a provider or the host and may hold personal data.
			log.warn("Delivering task {} failed ({})", claimed.task().taskId(), e.getClass().getSimpleName());
		}
	}
}
