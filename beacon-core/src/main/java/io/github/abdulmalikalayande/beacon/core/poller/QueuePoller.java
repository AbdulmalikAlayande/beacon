package io.github.abdulmalikalayande.beacon.core.poller;

import io.github.abdulmalikalayande.beacon.api.enums.NotificationChannel;
import io.github.abdulmalikalayande.beacon.core.delivery.DeliveryResult;
import io.github.abdulmalikalayande.beacon.core.delivery.DeliveryWorker;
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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.IntSupplier;
import java.util.function.LongSupplier;

/**
 * Keeps the queue moving. Each round puts stuck tasks back, expands new requests, and claims tasks
 * and hands them to the {@link DeliveryWorker}. Rounds follow each other quickly while there is work
 * and slowly when there is none.
 *
 * <p>Every channel has delivery threads of its own, and its tasks are claimed separately. If the SMS
 * provider hangs, only SMS waits.
 *
 * <p>Expanding asks the host for the user, which can take any amount of time, so it has a thread of its
 * own. A round waits for it only as long as {@link PollerSettings#expandBudget()} allows, and then goes
 * on delivering while it finishes.
 *
 * <p>Only as many tasks are claimed as can start at once. A task therefore never waits inside a server
 * while its stuck timeout runs, and an urgent one never waits behind others that were claimed earlier.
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
	private final DeliveryWorker worker;
	private final PollerSettings settings;
	private final LongSupplier nanoTime;

	private final Object lifecycle = new Object();
	private volatile boolean running;
	private volatile boolean moreWorkLikely;
	/** Kept across restarts: a delivery that outlives a stop still occupies its place. */
	private final List<Lane> lanes;
	private volatile ThreadPoolExecutor expanderThread;
	/** The expansion that was started last, until a round has seen its result. */
	private volatile Future<Integer> expansion;
	private ThreadPoolTaskScheduler scheduler;

	public QueuePoller(DatabaseNotificationQueue queue, RequestExpander expander, DeliveryWorker worker, PollerSettings settings) {
		this(queue, expander, worker, settings, System::nanoTime);
	}

	/** @param nanoTime measures how long expanding takes; it is never used as the time of day */
	QueuePoller(DatabaseNotificationQueue queue, RequestExpander expander, DeliveryWorker worker, PollerSettings settings,
				LongSupplier nanoTime) {
		this.queue = queue;
		this.expander = expander;
		this.worker = worker;
		this.settings = settings;
		this.nanoTime = nanoTime;
		this.lanes = Arrays.stream(NotificationChannel.values())
				.map(channel -> new Lane(channel, settings.threadsFor(channel))).toList();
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
			log.info("Queue poller started");
		}
	}

	/** Makes the poller ready for rounds without starting the timer, so that tests can run them one by one. */
	void open() {
		lanes.forEach(Lane::open);
		expanderThread = daemonThreads("beacon-expander-", 1);
		expansion = null; // one from before a restart may hang forever; two at once are safe, as with two servers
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
			expanderThread.shutdown();
			lanes.forEach(lane -> lane.threads.shutdown());
			try {
				if (!expanderThread.awaitTermination(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)) {
					log.warn("Queue poller stopped while a request was still being expanded");
				}
				for (Lane lane : lanes) {
					if (!lane.threads.awaitTermination(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)) {
						log.warn("Queue poller stopped while {} deliveries were still running", lane.channel);
					}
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
		List<Integer> results = new ArrayList<>();
		results.add(guarded("recovering stuck tasks", () -> {
			queue.recoverStuck(settings.stuckTimeout());
			return 0; // recovering says nothing about whether more work is waiting; the claims below do
		}));
		results.add(guarded("expanding requests", this::expandWithinBudget));
		for (Lane lane : lanes) {
			results.add(guarded("claiming " + lane.channel + " tasks", () -> claimAndHandOver(lane)));
		}

		// While all threads of a channel are busy nothing can be claimed for it, so it is unknown
		// whether tasks are waiting.
		boolean aLaneIsFull = lanes.stream().anyMatch(Lane::isFull);
		moreWorkLikely = !results.contains(FAILED) && (aLaneIsFull || results.stream().anyMatch(handled -> handled > 0));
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

	/**
	 * Expands on another thread and waits for it, but not for longer than the budget. If it is still
	 * busy after that, the round goes on without it, and no other expansion starts until it is done.
	 */
	private int expandWithinBudget() {
		long patience = 0; // for one that an earlier round has already waited for
		if (expansion == null) {
			expansion = expanderThread.submit(() -> guarded("expanding requests", this::expandRequests));
			patience = settings.expandBudget().toNanos();
		}
		try {
			int expanded = expansion.get(patience, TimeUnit.NANOSECONDS);
			expansion = null;
			return expanded;
		} catch (TimeoutException e) {
			if (patience > 0) {
				log.warn("Expanding requests takes longer than {}; deliveries go on in the meantime", settings.expandBudget());
			}
			return 1; // its work may be ready at any moment, so look again soon
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return FAILED;
		} catch (ExecutionException e) { // cannot happen: guarded() lets nothing escape
			expansion = null;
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

	private int claimAndHandOver(Lane lane) {
		int places = lane.free.drainPermits();
		if (places == 0) {
			return 0;
		}
		int used = 0;
		try {
			List<ClaimedTask> claimed = queue.claim(lane.channel, places);
			for (ClaimedTask task : claimed) {
				used++;
				handOver(lane, task);
			}
			return claimed.size();
		} finally {
			lane.free.release(places - used);
		}
	}

	/** Delivers on one of the channel's threads. The task's place is already taken; it is given back here. */
	private void handOver(Lane lane, ClaimedTask claimed) {
		try {
			lane.threads.execute(() -> {
				try {
					deliver(claimed);
				} finally {
					lane.free.release();
				}
			});
		} catch (RejectedExecutionException e) { // stopped in the meantime; the task is recovered later
			lane.free.release();
		}
	}

	private void deliver(ClaimedTask claimed) {
		try {
			if (!queue.refreshClaim(claimed)) {
				log.info("Delivery task {} was taken by another server, so it is not delivered here", claimed.task().taskId());
				return;
			}
			DeliveryResult result = worker.deliver(claimed.task());
			boolean stillOurs = result.isFinished()
					? queue.finish(claimed)
					: queue.putBack(claimed, result.tryAgainAt(), result.countsAsAttempt());
			if (!stillOurs) {
				log.info("Delivery task {} was no longer held here when it was done", claimed.task().taskId());
			}
		} catch (Throwable e) { // one bad task must not cost a delivery thread
			// Only the type: the message comes from a provider or the host and may hold personal data.
			log.warn("Delivering task {} failed ({})", claimed.task().taskId(), e.getClass().getSimpleName());
		}
	}

	/** Threads that start when they are needed and end after a quiet minute. */
	private static ThreadPoolExecutor daemonThreads(String namePrefix, int size) {
		CustomizableThreadFactory names = new CustomizableThreadFactory(namePrefix);
		names.setDaemon(true);
		ThreadPoolExecutor threads = new ThreadPoolExecutor(size, size, 1, TimeUnit.MINUTES, new LinkedBlockingQueue<>(), names);
		threads.allowCoreThreadTimeOut(true);
		return threads;
	}

	/** The delivery threads of one channel, and how many of them are free. */
	private static final class Lane {
		private final NotificationChannel channel;
		private final Semaphore free;
		private final int size;
		private volatile ThreadPoolExecutor threads;

		private Lane(NotificationChannel channel, int size) {
			this.channel = channel;
			this.size = size;
			this.free = new Semaphore(size);
		}

		private void open() {
			threads = daemonThreads("beacon-" + channel.name().toLowerCase(Locale.ROOT) + "-", size);
		}

		private boolean isFull() {
			return free.availablePermits() == 0;
		}
	}
}
