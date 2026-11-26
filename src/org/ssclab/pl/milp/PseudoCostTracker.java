package org.ssclab.pl.milp;

import org.ssclab.pl.milp.MilpManager.VERSUS_SEPARATION;

/**
 * Traccia gli pseudo-costi delle variabili intere/binarie durante il Branch & Bound
 * per una singola istanza di MILP (non statico, thread-safe per costruzione
 * poiche' aggiornato esclusivamente dal thread coordinatore dopo ogni ondata).
 *
 * <p>In fase di cold-start (nessuna osservazione disponibile) ricade su
 * Most Infeasible First (MIF) pesato con |c_j|.</p>
 */
final class PseudoCostTracker {

	private final double[] sumDown;
	private final int[] countDown;
	private final double[] sumUp;
	private final int[] countUp;

	private double globalSumDown = 0.0;
	private int globalCountDown = 0;
	private double globalSumUp = 0.0;
	private int globalCountUp = 0;

	PseudoCostTracker(int numVariables) {
		this.sumDown = new double[numVariables];
		this.countDown = new int[numVariables];
		this.sumUp = new double[numVariables];
		this.countUp = new int[numVariables];
	}

	/**
	 * Registra il degrado unitario osservato dopo aver risolto un nodo figlio.
	 */
	void record(int varIndex, VERSUS_SEPARATION versus, double fracChange, double degradation) {
		if (varIndex < 0 || varIndex >= sumDown.length || fracChange <= 1e-12) {
			return;
		}
		double unitDegradation = Math.max(0.0, degradation) / fracChange;
		if (versus == VERSUS_SEPARATION.MINOR) {
			sumDown[varIndex] += unitDegradation;
			countDown[varIndex]++;
			globalSumDown += unitDegradation;
			globalCountDown++;
		} else if (versus == VERSUS_SEPARATION.MAJOR) {
			sumUp[varIndex] += unitDegradation;
			countUp[varIndex]++;
			globalSumUp += unitDegradation;
			globalCountUp++;
		}
	}

	/**
	 * Calcola lo score di branching per la variabile {@code varIndex}.
	 * Piu' alto e' lo score, piu' la variabile e' promettente per il branching.
	 */
	double score(int varIndex, double frac, double absCj) {
		double fracDown = frac;
		double fracUp = 1.0 - frac;

		// Cold-start assoluto: nessuna osservazione ancora raccolta -> MIF pesato con |c_j|
		if (globalCountDown == 0 && globalCountUp == 0) {
			return Math.min(fracDown, fracUp) * (1.0 + absCj);
		}

		double avgDown = (globalCountDown > 0) ? (globalSumDown / globalCountDown) : 1.0;
		double avgUp = (globalCountUp > 0) ? (globalSumUp / globalCountUp) : 1.0;

		double psiDown = (countDown[varIndex] > 0) ? (sumDown[varIndex] / countDown[varIndex]) : avgDown;
		double psiUp = (countUp[varIndex] > 0) ? (sumUp[varIndex] / countUp[varIndex]) : avgUp;

		double dDown = psiDown * fracDown;
		double dUp = psiUp * fracUp;

		// Product rule (Achterberg): favorisce variabili con buon degrado su entrambi i rami,
		// con piccolo tie-breaker basato su |c_j| quando i degradi sono nulli/uguali.
		double productScore = Math.max(dDown, 1e-6) * Math.max(dUp, 1e-6);
		return productScore + 1e-9 * Math.min(fracDown, fracUp) * (1.0 + absCj);
	}
}
