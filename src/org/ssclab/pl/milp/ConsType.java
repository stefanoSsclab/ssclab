package org.ssclab.pl.milp;

/**
 * Enumeration used to define the type of relationship in a Constraint object.
 * 
 * @author Stefano Scarioli
 * @version 1.0
 * @see <a target="_new" href="http://www.ssclab.org">SSC Software www.sscLab.org</a>
 */

public enum  ConsType {
	/**
	 * To define a constraint of the type = 
	 */
	EQ("eq"), 
	/**
	 * To define a constraint of the type &lt; = 
	 */
	LE("le"), 
	/**
	 * To define a constraint of the type &gt; = 
	 */
	GE("ge"), 
	/**
	 * To define integer variables
	 */
	INT("integer"), 
	/**
	 * To define binary variables
	 */
	BIN("binary"), 
	/**
	 * For defining Upper bounds 
	 */
	UPPER("upper"), 
	/**
	 * For defining Lower bounds
	 */
	LOWER("lower"),
	/**
	 * To define semicontinuous variables
	 */
	SEMICONT("semicont"),
	/**
	 * To define a Special Ordered Set of type 1 (SOS1)
	 */
	SOS1("sos1"),
	/**
	 * To define a binary Special Ordered Set of type 1 (SOS1:BIN)
	 */
	SOS1_BIN("sos1:bin"),
	/**
	 * To define a forced binary Special Ordered Set of type 1 (SOS1:BIN:FORCE)
	 */
	SOS1_BIN_FORCE("sos1:bin:force"),
	/**
	 * To define an integer Special Ordered Set of type 1 (SOS1:INT)
	 */
	SOS1_INT("sos1:int"),
	/**
	 * To define a Special Ordered Set of type 2 (SOS2)
	 */
	SOS2("sos2"),
	/**
	 * To define a binary Special Ordered Set of type 2 (SOS2:BIN)
	 */
	SOS2_BIN("sos2:bin"),
	/**
	 * To define a forced binary Special Ordered Set of type 2 (SOS2:BIN:FORCE)
	 */
	SOS2_BIN_FORCE("sos2:bin:force"),
	/**
	 * To define an integer Special Ordered Set of type 2 (SOS2:INT)
	 */
	SOS2_INT("sos2:int");

	/**
	 * @return {@code true} if this relation type represents an SOS1 or SOS2 group declaration.
	 */
	public boolean isSos() {
		return this == SOS1 || this == SOS1_BIN || this == SOS1_BIN_FORCE || this == SOS1_INT
				|| this == SOS2 || this == SOS2_BIN || this == SOS2_BIN_FORCE || this == SOS2_INT;
	}
	
	/**
     * Constructor for ConsType enumeration.
     * 
     * @param value The value associated with the enumeration.
     */
	
	private String value;
	private ConsType(String value) { 
		this.value=value;
	}
	
	/**
     * Retrieves the value associated with the enumeration.
     * 
     * @return The value associated with the enumeration.
     */
	
	public String getValue() {
		return this.value;
	}
	
	 /**
     * Returns a string representation of the enumeration value.
     * 
     * @return A string representation of the enumeration value.
     */
	
	public String toString() {
		return this.value;
	}
	
	
	
}
