package org.ssclab.pl.milp.util;

public enum MILPThreadsNumber {

	AUTO(0, 0),
	N_1 (1, 1),
	N_2 (2, 1),
	N_4 (4, 2),
	N_6 (6, 3),
	N_8 (8, 4),
	N_10 (10, 5),
	N_12 (12, 6),
	N_16 (16, 8),
	N_20 (20, 10),
	N_24 (24, 12),
	N_32 (32, 16),
	N_64 (64, 32),
	N_128 (128, 64);

	/** Maximum worker threads used by the Branch-and-Cut engine to avoid lock contention and excess memory. */
	public static final int MAX_PLATFORM_THREADS = 16;

	private final int value;
	private final int num;

	private MILPThreadsNumber(int threads, int num_root_lp) {
		this.value = threads;
		this.num = num_root_lp;
	}

	/** Returns the effective maximum thread count for the current hardware (bounded by {@link #MAX_PLATFORM_THREADS}). */
	public static int getPlatformMaxThreads() {
		int cpus = Runtime.getRuntime().availableProcessors();
		return Math.max(1, Math.min(cpus, MAX_PLATFORM_THREADS));
	}

	public int getThread() {
		return this == AUTO ? getPlatformMaxThreads() : this.value;
	}

	public int getNumLp() {
		return this == AUTO ? Math.max(1, getPlatformMaxThreads() / 2) : this.num;
	}

	@Override
	public String toString() {
		return this == AUTO ? ("AUTO(" + getThread() + ")") : String.valueOf(this.value);
	}
}
