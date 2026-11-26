package org.ssclab.step.parallel;

import java.util.concurrent.CyclicBarrier;
import java.util.logging.Level;
import java.util.logging.Logger;

import org.ssclab.log.SscLogger;

 public class Task implements Runnable {

	private static final Logger logger=SscLogger.getLogger();
	private CyclicBarrier barrier;
	private Parallelizable step;

	public Task(CyclicBarrier barrier, Parallelizable step) {
		this.barrier = barrier;
		this.step = step;
	}

	public void run()  {
		try {
			step.run();
		}
		catch (Exception e) {
			logger.log(Level.SEVERE,"Execution run() method of ParallelProcesses",e);
			barrier.reset();   // sblocca gli altri thread bloccati su barrier.await()
			throw new RuntimeException(e);
		}
		try {
			barrier.await();
		}
		catch (Exception e) {
			// BrokenBarrierException o InterruptedException: un altro worker ha fallito
			Thread.currentThread().interrupt();
			logger.log(Level.WARNING,"Barrier interrupted in ParallelProcesses",e);
		}
	}
}
