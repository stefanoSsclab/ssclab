package org.ssclab.pl.milp;

/**
 * Signals a syntax or format error encountered while parsing a Linear Programming (LP)
 * or Mixed-Integer Linear Programming (MILP) problem formulation (Text, JSON, MPS, Sparse, Coefficient).
 *
 * <p>Extends {@link LPException} so callers catching {@code LPException} remain fully compatible.</p>
 */
public class ParseException extends LPException {

	private static final long serialVersionUID = 1L;

	public ParseException(String message) {
		super(message);
	}
}
