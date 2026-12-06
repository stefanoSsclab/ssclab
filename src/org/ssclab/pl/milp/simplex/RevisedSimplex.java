package org.ssclab.pl.milp.simplex;

import java.util.Arrays;
import java.util.logging.Logger;

import org.ssclab.i18n.RB;
import org.ssclab.log.SscLevel;
import org.ssclab.log.SscLogger;
import org.ssclab.pl.milp.Epsilons;
import org.ssclab.pl.milp.SolutionType;
import org.ssclab.pl.milp.util.LPThreadsNumber;

/**
 * Implementazione del Simplesso Riveduto (Revised Simplex) a due fasi con:
 * <ul>
 *   <li>Matrice dei vincoli A in formato Compressed Sparse Column (CSC)</li>
 *   <li>Fattorizzazione LU sparsa (L e U memorizzate per righe sparse, eliminazione con skip degli zeri)</li>
 *   <li>Eta-vectors sparsi (Product Form of the Inverse) con refactorizzazione periodica</li>
 * </ul>
 *
 * <p>Rispetta esattamente il contratto di {@link SimplexInterface} mantenendo
 * invariato il simplesso classico.</p>
 */
public final class RevisedSimplex implements SimplexInterface {

	private static final Logger logger = SscLogger.getLogger();
	private static final int REFACTOR_INTERVAL = 80;
	private static final double PIVOT_STABILITY_TOL = 1e-9;

	private final double[][] origA;
	private final double[] origB;
	private final double[] origC;
	
	private final double epsilon;
	private final double cepsilon;

	private int m;
	private final int n;
	private int nAux;

	private boolean isMilp = false;
	private long numIterationMax = 100_000_000L;
	private long numIterationPhaseOne = 0L;
	private long numIterationPhaseTotal = 0L;

	private SolutionType typeSolutionPhaseOne = null;
	private SolutionType typeSolutionPhaseTwo = null;

	// Stato attivo delle righe (eventuali righe ridondanti 0=0 rimosse in pulizia)
	private int[] activeRows;
	private int[] auxRow;
	private int[] basis;
	private double[] xB;
	private double[] workVec;

	// Matrice A in formato Compressed Sparse Column (CSC)
	private int[][] colRowIdx;
	private double[][] colVal;

	// Buffer denso temporaneo usato solo durante refactorize(), poi convertito in L/U sparsi
	private double[][] denseWork;
	private double[][] denseL;
	private int[] perm;
	private boolean luValid = false;

	// L (triangolare inferiore, diagonale 1 implicita) memorizzata in formato sparso per righe (per FTRAN)
	// e per colonne (per BTRAN)
	private int[][] lRowIdx;
	private double[][] lRowVal;
	private int[][] lColIdx;
	private double[][] lColVal;

	// U (triangolare superiore) memorizzata in formato sparso per righe (per FTRAN)
	// e per colonne (per BTRAN), piu' diagonale uDiag
	private double[] uDiag;
	private int[][] uRowIdx;
	private double[][] uRowVal;
	private int[][] uColIdx;
	private double[][] uColVal;

	// Eta-vectors sparsi per Product Form of the Inverse
	private final int[] etaPivotRow = new int[REFACTOR_INTERVAL + 4];
	private final double[] etaPivotVal = new double[REFACTOR_INTERVAL + 4];
	private final int[][] etaIdx = new int[REFACTOR_INTERVAL + 4][];
	private final double[][] etaVal = new double[REFACTOR_INTERVAL + 4][];
	private int etaCount = 0;

	public RevisedSimplex(double[][] A, double[] B, double[] C, Epsilons epsilons) throws SimplexException {
		if (A == null || B == null || C == null || epsilons == null) {
			throw new SimplexException("Parametri nulli nel costruttore di RevisedSimplex");
		}
		this.m = A.length;
		this.n = C.length;
		if (B.length != this.m) {
			throw new SimplexException("Il numero di righe di A non corrisponde alla lunghezza di B");
		}
		if (this.m > 0 && A[0].length != this.n) {
			throw new SimplexException("Il numero di colonne di A non corrisponde alla lunghezza di C");
		}
		this.origA = A;
		this.origB = B;
		this.origC = C;
		
		this.epsilon = epsilons.epsilon.getValue();
		this.cepsilon = epsilons.cepsilon.getValue();

		this.activeRows = new int[this.m];
		for (int i = 0; i < this.m; i++) {
			this.activeRows[i] = i;
		}
		buildSparseColumns();
	}

	private void buildSparseColumns() {
		colRowIdx = new int[n][];
		colVal = new double[n][];
		int[] tmpIdx = new int[m];
		double[] tmpVal = new double[m];
		for (int j = 0; j < n; j++) {
			int count = 0;
			for (int i = 0; i < m; i++) {
				double v = origA[activeRows[i]][j];
				if (v != 0.0) {
					tmpIdx[count] = i;
					tmpVal[count] = v;
					count++;
				}
			}
			colRowIdx[j] = Arrays.copyOf(tmpIdx, count);
			colVal[j] = Arrays.copyOf(tmpVal, count);
		}
	}

	@Override
	public void setMilp(boolean isMilp) {
		this.isMilp = isMilp;
	}

	@Override
	public void setNumIterationMax(long numIterationMax) {
		this.numIterationMax = numIterationMax;
	}

	@Override
	public void setThreadsNumber(LPThreadsNumber threadsNumber) {
	
	}

	@Override
	public long getNumIterationPhaseOne() {
		return numIterationPhaseOne;
	}

	@Override
	public long getNumIterationPhaseTotal() {
		return numIterationPhaseTotal;
	}

	@Override
	public int[] getFinalBasis() {
		return this.basis;
	}

	@Override
	public double[] getFinalValuesBasis() {
		return this.xB;
	}

	@Override
	public SolutionType runPhaseOne() throws SimplexException {
		this.basis = new int[m];
		this.xB = new double[m];
		this.workVec = new double[m];
		boolean[] hasCanonical = new boolean[m];
		Arrays.fill(this.basis, -1);

		for (int row = 0; row < m; row++) {
			for (int j = 0; j < n; j++) {
				if (colRowIdx[j].length == 1 && colRowIdx[j][0] == row && colVal[j][0] == 1.0) {
					basis[row] = j;
					hasCanonical[row] = true;
				}
			}
		}

		nAux = 0;
		int[] tmpAuxRow = new int[m];
		for (int row = 0; row < m; row++) {
			if (!hasCanonical[row]) {
				basis[row] = n + nAux;
				tmpAuxRow[nAux] = row;
				nAux++;
			}
		}
		this.auxRow = Arrays.copyOf(tmpAuxRow, nAux);

		for (int i = 0; i < m; i++) {
			xB[i] = origB[activeRows[i]];
		}
		initIdentityLU();

		if (nAux == 0) {
			numIterationPhaseOne = 0L;
			typeSolutionPhaseOne = SolutionType.OPTIMUM;
			if (!isMilp) {
				logger.log(SscLevel.INFO, RB.getString("it.ssc.pl.milp.Phase1.msg1") + 0.0);
			}
			return typeSolutionPhaseOne;
		}

		double[] phase1Costs = new double[n + nAux];
		for (int j = n; j < n + nAux; j++) {
			phase1Costs[j] = -1.0;
		}

		long iter = 0L;
		SolutionType sol = SolutionType.MAX_ITERATIUM;
		double[] pi = new double[m];
		double[] d = new double[m];
		boolean[] inBasis = new boolean[n + nAux];
		for (int i = 0; i < m; i++) {
			inBasis[basis[i]] = true;
		}

		while (iter < numIterationMax) {
			computeDuals(phase1Costs, pi);

			int varIn = selectEnteringVariable(phase1Costs, pi, inBasis, n);
			if (varIn == -1) {
				sol = SolutionType.OPTIMUM;
				break;
			}

			solveColumnFTRAN(varIn, d);

			int rowOut = selectLeavingRow(d);
			if (rowOut == -1) {
				sol = SolutionType.ILLIMITATUM;
				break;
			}

			int varOut = basis[rowOut];
			inBasis[varOut] = false;
			inBasis[varIn] = true;
			pivotBasis(rowOut, varIn, d);
			iter++;
		}

		numIterationPhaseOne = iter;
		if (sol == SolutionType.MAX_ITERATIUM) {
			logger.log(SscLevel.WARNING, "Raggiunto il massimo numero di iterazioni " + numIterationMax);
		}

		double z = 0.0;
		for (int i = 0; i < m; i++) {
			if (basis[i] >= n) {
				z -= xB[i];
			}
		}

		if (!isMilp) {
			logger.log(SscLevel.INFO, RB.getString("it.ssc.pl.milp.Phase1.msg1") + z);
		}

		if (sol == SolutionType.OPTIMUM && Math.abs(z) > this.cepsilon) {
			if (!isMilp) {
				logger.log(SscLevel.WARNING, RB.getString("it.ssc.pl.milp.Phase1.msg2") + cepsilon);
				logger.log(SscLevel.WARNING, RB.getString("it.ssc.pl.milp.Phase1.msg3"));
			}
			sol = SolutionType.VUOTUM;
		} else if (sol == SolutionType.ILLIMITATUM) {
			if (!isMilp) {
				logger.log(SscLevel.WARNING, "Fase Uno non ha raggiunto convergenza - Ottenuto ottimo illimitato. ");
			}
		}

		this.typeSolutionPhaseOne = sol;
		return sol;
	}

	@Override
	public SolutionType runPhaseTwo() throws Exception {
		if (this.typeSolutionPhaseOne != SolutionType.OPTIMUM) {
			throw new SimplexException("Attenzione, la regione ammissibile del problema e' vuota. Non esistono soluzioni !");
		}

		boolean cleaned = cleanAuxiliaryVariablesFromBasis();

		if (m == 0) {
			numIterationPhaseTotal = numIterationPhaseOne;
			typeSolutionPhaseTwo = SolutionType.OPTIMUM;
			return typeSolutionPhaseTwo;
		}

		// Se non abbiamo appena refactorizzato in cleanAuxiliary, oppure se siamo usciti da Fase 1
		// con Eta accumulati, refactorizziamo solo se necessario
		if (!luValid || etaCount > 0 || cleaned) {
			refactorize();
		}

		long iter = numIterationPhaseOne;
		double[] pi = new double[m];
		double[] d = new double[m];
		boolean[] inBasis = new boolean[n];
		for (int i = 0; i < m; i++) {
			if (basis[i] >= 0 && basis[i] < n) {
				inBasis[basis[i]] = true;
			}
		}

		while (iter < numIterationMax) {
			computeDuals(origC, pi);

			int varIn = selectEnteringVariable(origC, pi, inBasis, n);
			if (varIn == -1) {
				numIterationPhaseTotal = iter;
				typeSolutionPhaseTwo = SolutionType.OPTIMUM;
				return typeSolutionPhaseTwo;
			}

			solveColumnFTRAN(varIn, d);

			int rowOut = selectLeavingRow(d);
			if (rowOut == -1) {
				numIterationPhaseTotal = iter;
				typeSolutionPhaseTwo = SolutionType.ILLIMITATUM;
				return typeSolutionPhaseTwo;
			}

			int varOut = basis[rowOut];
			if (varOut >= 0 && varOut < n) {
				inBasis[varOut] = false;
			}
			inBasis[varIn] = true;
			pivotBasis(rowOut, varIn, d);
			iter++;
		}

		numIterationPhaseTotal = iter;
		logger.log(SscLevel.WARNING, "Raggiunto il massimo numero di iterazioni " + numIterationMax);
		typeSolutionPhaseTwo = SolutionType.MAX_ITERATIUM;
		return typeSolutionPhaseTwo;
	}

	private boolean cleanAuxiliaryVariablesFromBasis() throws SimplexException {
		if (nAux == 0) {
			return false;
		}
		boolean hasAux = false;
		for (int i = 0; i < m; i++) {
			if (basis[i] >= n) {
				hasAux = true;
				break;
			}
		}
		if (!hasAux) {
			return false;
		}

		refactorize();
		boolean[] inBasis = new boolean[n + nAux];
		for (int i = 0; i < m; i++) {
			inBasis[basis[i]] = true;
		}

		double[] rowInv = new double[m];
		double[] d = new double[m];
		boolean[] removeRow = new boolean[m];
		int removedCount = 0;

		for (int i = 0; i < m; i++) {
			if (basis[i] >= n) {
				Arrays.fill(rowInv, 0.0);
				rowInv[i] = 1.0;
				solveBTRAN(rowInv);

				int enterCol = -1;
				for (int j = 0; j < n; j++) {
					if (inBasis[j]) {
						continue;
					}
					double dot = dotColumn(rowInv, j);
					if (Math.abs(dot) > epsilon) {
						enterCol = j;
						break;
					}
				}

				if (enterCol != -1) {
					solveColumnFTRAN(enterCol, d);
					int oldAux = basis[i];
					inBasis[oldAux] = false;
					inBasis[enterCol] = true;
					pivotBasis(i, enterCol, d);
					numIterationPhaseOne++;
				} else {
					removeRow[i] = true;
					removedCount++;
				}
			}
		}

		if (removedCount > 0) {
			int newM = m - removedCount;
			int[] newActiveRows = new int[newM];
			int[] newBasis = new int[newM];
			double[] newXB = new double[newM];
			int idx = 0;
			for (int i = 0; i < m; i++) {
				if (!removeRow[i]) {
					newActiveRows[idx] = activeRows[i];
					newBasis[idx] = basis[i];
					newXB[idx] = xB[i];
					idx++;
				}
			}
			this.m = newM;
			this.activeRows = newActiveRows;
			this.basis = newBasis;
			this.xB = newXB;
			this.workVec = new double[newM];
			this.luValid = false;
			buildSparseColumns();
		}
		return true;
	}

	private boolean isBaseDegenerate() {
		for (int i = 0; i < m; i++) {
			if (Math.abs(xB[i]) <= epsilon) {
				return true;
			}
		}
		return false;
	}

	private int selectEnteringVariable(double[] costs, double[] pi, boolean[] inBasis, int maxCol) {
		boolean degenerate = isBaseDegenerate();
		int bestCol = -1;
		double bestRc = 0.0;

		for (int j = 0; j < maxCol; j++) {
			if (inBasis[j]) {
				continue;
			}
			double cj = costs[j];
			double rc = cj - dotColumn(pi, j);
			// Tolleranza scalata rispetto a |c_j| per evitare falsi positivi dovuti ad arrotondamenti
			// quando i coefficienti di costo sono grandi (es. 1e5 -> errore 1e-10).
			double rcTol = epsilon * (1.0 + Math.abs(cj));
			if (rc > rcTol) {
				if (degenerate) {
					return j;
				}
				if (rc > bestRc) {
					bestRc = rc;
					bestCol = j;
				}
			}
		}
		return bestCol;
	}

	private int selectLeavingRow(double[] d) {
		int outRow = -1;
		double minRatio = Double.POSITIVE_INFINITY;
		final double ratioTieTol = 1e-13;
		for (int i = 0; i < m; i++) {
			double di = d[i];
			if (di > epsilon) {
				double val = (xB[i] <= 1e-12) ? 0.0 : xB[i];
				double ratio = val / di;
				if (ratio < minRatio - ratioTieTol) {
					minRatio = ratio;
					outRow = i;
				} else if (Math.abs(ratio - minRatio) <= ratioTieTol && outRow != -1) {
					if (basis[i] < basis[outRow]) {
						outRow = i;
					}
				}
			}
		}
		return outRow;
	}

	private double dotColumn(double[] vec, int col) {
		int[] rows = colRowIdx[col];
		double[] vals = colVal[col];
		double sum = 0.0;
		for (int k = 0; k < rows.length; k++) {
			sum += vec[rows[k]] * vals[k];
		}
		return sum;
	}

	private void pivotBasis(int rowOut, int varIn, double[] d) throws SimplexException {
		double pivotVal = d[rowOut];
		double theta = xB[rowOut] / pivotVal;
		if (theta < 0.0) {
			theta = 0.0;
		}
		for (int i = 0; i < m; i++) {
			if (i == rowOut) {
				xB[i] = theta;
			} else if (d[i] != 0.0) {
				double nv = xB[i] - theta * d[i];
				xB[i] = (Math.abs(nv) <= 1e-14) ? 0.0 : nv;
			}
		}
		basis[rowOut] = varIn;

		if (Math.abs(pivotVal) < PIVOT_STABILITY_TOL || etaCount >= REFACTOR_INTERVAL) {
			refactorize();
		} else {
			// Memorizza l'Eta-vector in formato sparso (solo gli elementi non-zero fuori da rowOut)
			int nnz = 0;
			for (int i = 0; i < m; i++) {
				if (i != rowOut && Math.abs(d[i]) > 1e-15) {
					nnz++;
				}
			}
			int[] idx = new int[nnz];
			double[] val = new double[nnz];
			int pos = 0;
			for (int i = 0; i < m; i++) {
				if (i != rowOut && Math.abs(d[i]) > 1e-15) {
					idx[pos] = i;
					val[pos] = d[i];
					pos++;
				}
			}
			etaPivotRow[etaCount] = rowOut;
			etaPivotVal[etaCount] = pivotVal;
			etaIdx[etaCount] = idx;
			etaVal[etaCount] = val;
			etaCount++;
		}
	}

	private void computeDuals(double[] costs, double[] pi) {
		for (int i = 0; i < m; i++) {
			pi[i] = costs[basis[i]];
		}
		solveBTRAN(pi);
	}

	private void solveColumnFTRAN(int col, double[] out) {
		Arrays.fill(out, 0.0);
		if (col < n) {
			int[] rows = colRowIdx[col];
			double[] vals = colVal[col];
			for (int k = 0; k < rows.length; k++) {
				out[rows[k]] = vals[k];
			}
		} else {
			out[auxRow[col - n]] = 1.0;
		}
		solveFTRAN(out);
	}

	private void initIdentityLU() {
		perm = new int[m];
		uDiag = new double[m];
		lRowIdx = new int[m][0];
		lRowVal = new double[m][0];
		lColIdx = new int[m][0];
		lColVal = new double[m][0];
		uRowIdx = new int[m][0];
		uRowVal = new double[m][0];
		uColIdx = new int[m][0];
		uColVal = new double[m][0];
		for (int i = 0; i < m; i++) {
			perm[i] = i;
			uDiag[i] = 1.0;
		}
		etaCount = 0;
		luValid = true;
	}

	/**
	 * Fattorizzazione LU sparsa della base corrente B con pivoting parziale e
	 * skip completo degli zeri, seguita da conversione in struttura sparsa per
	 * righe e colonne di L e U.
	 */
	private void refactorize() throws SimplexException {
		if (m == 0) {
			etaCount = 0;
			luValid = true;
			return;
		}
		if (denseWork == null || denseWork.length != m) {
			denseWork = new double[m][m];
			denseL = new double[m][m];
			perm = new int[m];
			uDiag = new double[m];
			lRowIdx = new int[m][];
			lRowVal = new double[m][];
			lColIdx = new int[m][];
			lColVal = new double[m][];
			uRowIdx = new int[m][];
			uRowVal = new double[m][];
			uColIdx = new int[m][];
			uColVal = new double[m][];
		}

		for (int i = 0; i < m; i++) {
			Arrays.fill(denseWork[i], 0.0);
			Arrays.fill(denseL[i], 0.0);
			perm[i] = i;
		}
		for (int colPos = 0; colPos < m; colPos++) {
			int varIdx = basis[colPos];
			if (varIdx < n) {
				int[] rows = colRowIdx[varIdx];
				double[] vals = colVal[varIdx];
				for (int k = 0; k < rows.length; k++) {
					denseWork[rows[k]][colPos] = vals[k];
				}
			} else {
				denseWork[auxRow[varIdx - n]][colPos] = 1.0;
			}
		}

		// Eliminazione di Gauss con skip degli zeri (sfrutta l'alta sparsita' di B)
		for (int k = 0; k < m; k++) {
			int pivotRow = k;
			double maxVal = Math.abs(denseWork[k][k]);
			for (int i = k + 1; i < m; i++) {
				double av = Math.abs(denseWork[i][k]);
				if (av > maxVal) {
					maxVal = av;
					pivotRow = i;
				}
			}
			if (maxVal < 1e-13) {
				throw new SimplexException("Base singolare durante la refactorizzazione LU nel Simplesso Riveduto");
			}
			if (pivotRow != k) {
				double[] tmpU = denseWork[k];
				denseWork[k] = denseWork[pivotRow];
				denseWork[pivotRow] = tmpU;

				double[] tmpL = denseL[k];
				denseL[k] = denseL[pivotRow];
				denseL[pivotRow] = tmpL;

				int tmpP = perm[k];
				perm[k] = perm[pivotRow];
				perm[pivotRow] = tmpP;
			}

			double diag = denseWork[k][k];
			double[] rowK = denseWork[k];
			// Raccoglie gli indici non-zero della riga k oltre la diagonale per evitare di scorrere gli zeri
			int nzCount = 0;
			for (int j = k + 1; j < m; j++) {
				if (rowK[j] != 0.0) {
					nzCount++;
				}
			}
			if (nzCount > 0) {
				int[] nzCols = new int[nzCount];
				int pos = 0;
				for (int j = k + 1; j < m; j++) {
					if (rowK[j] != 0.0) {
						nzCols[pos++] = j;
					}
				}
				for (int i = k + 1; i < m; i++) {
					double[] rowI = denseWork[i];
					double rik = rowI[k];
					if (rik == 0.0) {
						continue;
					}
					double factor = rik / diag;
					denseL[i][k] = factor;
					rowI[k] = 0.0;
					for (int p = 0; p < nzCount; p++) {
						int j = nzCols[p];
						rowI[j] -= factor * rowK[j];
					}
				}
			} else {
				for (int i = k + 1; i < m; i++) {
					double rik = denseWork[i][k];
					if (rik != 0.0) {
						denseL[i][k] = rik / diag;
						denseWork[i][k] = 0.0;
					}
				}
			}
		}

		// Converte L e U in formato sparso sia per righe (FTRAN) sia per colonne (BTRAN)
		buildSparseLU();

		etaCount = 0;
		luValid = true;

		// Ricalcola xB = B^-1 * b
		for (int i = 0; i < m; i++) {
			xB[i] = origB[activeRows[i]];
		}
		solveFTRAN(xB);
		for (int i = 0; i < m; i++) {
			if (xB[i] < 0.0 && xB[i] > -epsilon) {
				xB[i] = 0.0;
			}
		}
	}

	private void buildSparseLU() {
		int[] tmpIdx = new int[m];
		double[] tmpVal = new double[m];
		int[] lColCounts = new int[m];
		int[] uColCounts = new int[m];

		for (int i = 0; i < m; i++) {
			// L riga i (colonne j < i)
			int lc = 0;
			double[] li = denseL[i];
			for (int j = 0; j < i; j++) {
				if (li[j] != 0.0) {
					tmpIdx[lc] = j;
					tmpVal[lc] = li[j];
					lc++;
					lColCounts[j]++;
				}
			}
			lRowIdx[i] = Arrays.copyOf(tmpIdx, lc);
			lRowVal[i] = Arrays.copyOf(tmpVal, lc);

			// U riga i (diagonale + colonne j > i)
			double[] ui = denseWork[i];
			uDiag[i] = ui[i];
			int uc = 0;
			for (int j = i + 1; j < m; j++) {
				if (ui[j] != 0.0) {
					tmpIdx[uc] = j;
					tmpVal[uc] = ui[j];
					uc++;
					uColCounts[j]++;
				}
			}
			uRowIdx[i] = Arrays.copyOf(tmpIdx, uc);
			uRowVal[i] = Arrays.copyOf(tmpVal, uc);
		}

		for (int j = 0; j < m; j++) {
			lColIdx[j] = new int[lColCounts[j]];
			lColVal[j] = new double[lColCounts[j]];
			uColIdx[j] = new int[uColCounts[j]];
			uColVal[j] = new double[uColCounts[j]];
			lColCounts[j] = 0;
			uColCounts[j] = 0;
		}

		for (int i = 0; i < m; i++) {
			int[] lri = lRowIdx[i];
			double[] lrv = lRowVal[i];
			for (int k = 0; k < lri.length; k++) {
				int j = lri[k];
				int pos = lColCounts[j]++;
				lColIdx[j][pos] = i;
				lColVal[j][pos] = lrv[k];
			}
			int[] uri = uRowIdx[i];
			double[] urv = uRowVal[i];
			for (int k = 0; k < uri.length; k++) {
				int j = uri[k];
				int pos = uColCounts[j]++;
				uColIdx[j][pos] = i;
				uColVal[j][pos] = urv[k];
			}
		}
	}

	/**
	 * FTRAN sparso: risolve B * x = rhs in-place usando L/U sparsi + Eta-vectors sparsi.
	 */
	private void solveFTRAN(double[] v) {
		if (!luValid || m == 0) {
			return;
		}
		double[] w = this.workVec;
		for (int i = 0; i < m; i++) {
			w[i] = v[perm[i]];
		}
		// Forward substitution su L sparsa
		for (int i = 0; i < m; i++) {
			int[] idx = lRowIdx[i];
			if (idx.length > 0) {
				double[] val = lRowVal[i];
				double sum = w[i];
				for (int k = 0; k < idx.length; k++) {
					sum -= val[k] * w[idx[k]];
				}
				w[i] = sum;
			}
		}
		// Backward substitution su U sparsa
		for (int i = m - 1; i >= 0; i--) {
			int[] idx = uRowIdx[i];
			double sum = w[i];
			if (idx.length > 0) {
				double[] val = uRowVal[i];
				for (int k = 0; k < idx.length; k++) {
					sum -= val[k] * w[idx[k]];
				}
			}
			w[i] = sum / uDiag[i];
		}
		System.arraycopy(w, 0, v, 0, m);

		// Applica in avanti gli Eta-vectors sparsi
		for (int e = 0; e < etaCount; e++) {
			int p = etaPivotRow[e];
			double vp = v[p] / etaPivotVal[e];
			v[p] = vp;
			if (vp != 0.0) {
				int[] idx = etaIdx[e];
				double[] val = etaVal[e];
				for (int k = 0; k < idx.length; k++) {
					v[idx[k]] -= val[k] * vp;
				}
			}
		}
	}

	/**
	 * BTRAN sparso: risolve pi^T * B = c_B^T in-place usando Eta-vectors sparsi + U^T + L^T + P^T.
	 */
	private void solveBTRAN(double[] v) {
		if (!luValid || m == 0) {
			return;
		}
		// 1. Eta-vectors sparsi all'indietro
		for (int e = etaCount - 1; e >= 0; e--) {
			int p = etaPivotRow[e];
			int[] idx = etaIdx[e];
			double[] val = etaVal[e];
			double dot = v[p];
			for (int k = 0; k < idx.length; k++) {
				dot -= v[idx[k]] * val[k];
			}
			v[p] = dot / etaPivotVal[e];
		}
		// 2. Forward substitution su U^T (usando colonne sparse di U)
		double[] w = this.workVec;
		for (int i = 0; i < m; i++) {
			int[] idx = uColIdx[i];
			double sum = v[i];
			if (idx.length > 0) {
				double[] val = uColVal[i];
				for (int k = 0; k < idx.length; k++) {
					sum -= val[k] * w[idx[k]];
				}
			}
			w[i] = sum / uDiag[i];
		}
		// 3. Backward substitution su L^T (usando colonne sparse di L)
		for (int i = m - 1; i >= 0; i--) {
			int[] idx = lColIdx[i];
			if (idx.length > 0) {
				double[] val = lColVal[i];
				double sum = w[i];
				for (int k = 0; k < idx.length; k++) {
					sum -= val[k] * w[idx[k]];
				}
				w[i] = sum;
			}
		}
		// 4. P^T
		for (int i = 0; i < m; i++) {
			v[perm[i]] = w[i];
		}
	}
}
