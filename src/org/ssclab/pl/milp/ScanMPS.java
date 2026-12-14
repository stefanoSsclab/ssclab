package org.ssclab.pl.milp;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.StringReader;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;

import org.ssclab.i18n.RB;
import org.ssclab.log.SscLogger;

/**
 * Parser for MPS (Mathematical Programming System) format.
 * Supports both fixed-width and free-format MPS files.
 * Handles NAME, OBJSENSE, OBJNAME, ROWS, COLUMNS, RHS, RANGES, BOUNDS, SOS, ENDATA sections.
 * Performs strict validation and throws descriptive ParseException on any syntax or section error.
 *
 * @author Stefano Scarioli
 */
final class ScanMPS {

	private static final Logger logger = SscLogger.getLogger();

	// Valid MPS section headers
	private static final Set<String> VALID_SECTIONS = new HashSet<>(Arrays.asList(
		"NAME", "OBJSENSE", "OBJNAME", "ROWS", "COLUMNS", "RHS", "RANGES", "BOUNDS", "SOS", "ENDATA"
	));

	// Problem metadata
	private String problemName = "";
	private String objectiveRowName = null;
	private String specifiedObjName = null;
	private GoalType goalType = GoalType.MIN; // MPS default is MIN

	// Active sets (first encountered wins according to MPS standard)
	private String activeRhsSet = null;
	private String activeRangeSet = null;
	private String activeBoundSet = null;

	// Ordered list of variable names (preserves insertion order)
	private LinkedHashMap<String, Integer> varIndex = new LinkedHashMap<>();

	// Row types: N, L, G, E
	private LinkedHashMap<String, String> rowTypes = new LinkedHashMap<>();

	// Matrix coefficients: rowName -> (colName -> value)
	private HashMap<String, HashMap<String, Double>> matrixA = new HashMap<>();

	// RHS values per row
	private HashMap<String, Double> rhsValues = new HashMap<>();

	// RANGES values per row
	private HashMap<String, Double> rangeValues = new HashMap<>();

	// Variable bounds
	private HashMap<String, Double> upperBounds = new HashMap<>();
	private HashMap<String, Double> lowerBounds = new HashMap<>();
	private HashSet<String> freeVars = new HashSet<>();
	private HashSet<String> minusInfVars = new HashSet<>();

	// Variable types
	private HashSet<String> integerVars = new HashSet<>();
	private HashSet<String> binaryVars = new HashSet<>();
	private HashSet<String> semicontVars = new HashSet<>();
	private HashSet<String> intorgVars = new HashSet<>(); // vars defined inside INTORG block

	// SOS groups
	private ArrayList<SosGroup> sosGroups = new ArrayList<>();
	private Set<String> declaredSosVars = new HashSet<>();
	private String currentSosType = null; // "S1" or "S2"
	private String currentSosSetName = null;
	private java.util.List<SosMember> currentSosMembers = new java.util.ArrayList<>();

	private static class SosMember {
		String varName;
		double weight;
		int lineNum;

		SosMember(String varName, double weight, int lineNum) {
			this.varName = varName;
			this.weight = weight;
			this.lineNum = lineNum;
		}
	}

	private boolean isMilp = false;

	public ScanMPS(String mpsContent) throws LPException {
		if (mpsContent == null || mpsContent.trim().isEmpty()) {
			throw new ParseException(RB.getString("org.ssclab.pl.milp.mps.msg11"));
		}
		parse(new BufferedReader(new StringReader(mpsContent)));
	}

	public ScanMPS(BufferedReader br) throws LPException {
		if (br == null) {
			throw new ParseException(RB.getString("org.ssclab.pl.milp.mps.msg11"));
		}
		parse(br);
	}

	private void parse(BufferedReader br) throws LPException {
		String line;
		int lineNumber = 0;
		String currentSection = "";
		boolean inIntegerBlock = false;
		boolean rowsSectionFound = false;
		boolean columnsSectionFound = false;
		boolean endataFound = false;

		// Track visited sections to detect duplicates or out-of-order headers
		Set<String> visitedSections = new HashSet<>();

		try {
			while ((line = br.readLine()) != null) {
				lineNumber++;

				// Skip comments and blank lines
				if (line.isEmpty() || line.startsWith("*") || line.trim().isEmpty()) {
					continue;
				}

				// If data or header appears after ENDATA
				if (endataFound) {
					throw new ParseException(RB.format("org.ssclab.pl.milp.mps.msg15", lineNumber));
				}

				// Check for section header (starts at column 0 without leading whitespace)
				char firstChar = line.charAt(0);
				if (firstChar != ' ' && firstChar != '\t') {
					String[] headerTokens = line.trim().split("\\s+");
					String keyword = headerTokens[0].toUpperCase();

					// Strict validation: header MUST be in VALID_SECTIONS
					if (!VALID_SECTIONS.contains(keyword)) {
						throw new ParseException(RB.format("org.ssclab.pl.milp.mps.msg13", headerTokens[0], lineNumber));
					}

					// Check duplicates (e.g., duplicate ROWS, COLUMNS, etc.)
					if (visitedSections.contains(keyword) && !keyword.equals("SOS")) {
						throw new ParseException(RB.format("org.ssclab.pl.milp.mps.msg16", keyword, lineNumber));
					}
					visitedSections.add(keyword);

					// Section order checks
					if (keyword.equals("COLUMNS") && !rowsSectionFound) {
						throw new ParseException(RB.format("org.ssclab.pl.milp.mps.msg2", lineNumber));
					}
					if ((keyword.equals("RHS") || keyword.equals("RANGES") || keyword.equals("BOUNDS") || keyword.equals("SOS")) && !columnsSectionFound) {
						throw new ParseException(RB.format("org.ssclab.pl.milp.mps.msg16", keyword, lineNumber));
					}

					if (currentSection.equals("SOS")) {
						finalizeCurrentSosGroup(lineNumber);
					}

					currentSection = keyword;

					if (keyword.equals("NAME")) {
						if (headerTokens.length > 1) {
							this.problemName = headerTokens[1];
						}
					} else if (keyword.equals("OBJSENSE")) {
						if (headerTokens.length > 1) {
							parseObjSense(headerTokens[1], lineNumber);
						}
					} else if (keyword.equals("OBJNAME")) {
						if (headerTokens.length > 1) {
							this.specifiedObjName = headerTokens[1];
						}
					} else if (keyword.equals("ROWS")) {
						rowsSectionFound = true;
					} else if (keyword.equals("COLUMNS")) {
						columnsSectionFound = true;
					} else if (keyword.equals("ENDATA")) {
						endataFound = true;
					} else if (keyword.equals("SOS")) {
						this.isMilp = true;
					}
					continue;
				}

				// Data line (indented with whitespace)
				String trimmed = line.trim();
				if (trimmed.isEmpty()) continue;

				// Data line without any preceding section header
				if (currentSection.isEmpty()) {
					throw new ParseException(RB.format("org.ssclab.pl.milp.mps.msg1", lineNumber, line));
				}

				switch (currentSection) {
					case "NAME":
						if (this.problemName.isEmpty()) {
							this.problemName = trimmed.split("\\s+")[0];
						}
						break;
					case "OBJSENSE":
						parseObjSense(trimmed.split("\\s+")[0], lineNumber);
						break;
					case "OBJNAME":
						this.specifiedObjName = trimmed.split("\\s+")[0];
						break;
					case "ROWS":
						parseRowsLine(trimmed, lineNumber);
						break;
					case "COLUMNS":
						inIntegerBlock = parseColumnsLine(trimmed, inIntegerBlock, lineNumber);
						break;
					case "RHS":
						parseRHSLine(trimmed, lineNumber);
						break;
					case "RANGES":
						parseRangesLine(trimmed, lineNumber);
						break;
					case "BOUNDS":
						parseBoundsLine(trimmed, lineNumber);
						break;
					case "SOS":
						parseSosLine(trimmed, lineNumber);
						break;
					default:
						throw new ParseException(RB.format("org.ssclab.pl.milp.mps.msg1", lineNumber, line));
				}
			}
		} catch (LPException e) {
			throw e;
		} catch (IOException e) {
			throw new LPException("IO Error reading MPS: " + e.getMessage());
		}

		// Strict validation of file completion
		if (currentSection.equals("SOS")) {
			finalizeCurrentSosGroup(lineNumber);
		}
		if (visitedSections.contains("SOS") && sosGroups.isEmpty()) {
			throw new ParseException(RB.getString("it.ssc.pl.milp.ScanConstraintFromString.msg13"));
		}
		if (!endataFound) {
			throw new ParseException(RB.getString("org.ssclab.pl.milp.mps.msg14"));
		}
		if (!rowsSectionFound) {
			throw new ParseException(RB.format("org.ssclab.pl.milp.mps.msg2", lineNumber));
		}
		if (!columnsSectionFound || varIndex.isEmpty()) {
			throw new ParseException(RB.getString("org.ssclab.pl.milp.mps.msg10"));
		}

		// Determine objective row
		if (specifiedObjName != null) {
			if (!rowTypes.containsKey(specifiedObjName) || !rowTypes.get(specifiedObjName).equals("N")) {
				throw new ParseException(RB.format("org.ssclab.pl.milp.mps.msg12", specifiedObjName));
			}
			this.objectiveRowName = specifiedObjName;
		} else if (this.objectiveRowName == null) {
			throw new ParseException(RB.getString("org.ssclab.pl.milp.mps.msg3"));
		}

		// Apply standard MPS default bounds for variables defined inside INTORG blocks:
		// Any variable in INTORG without explicit bounds in BOUNDS defaults to binary [0, 1].
		for (String intVar : intorgVars) {
			if (!upperBounds.containsKey(intVar) && !lowerBounds.containsKey(intVar)
					&& !freeVars.contains(intVar) && !minusInfVars.contains(intVar)) {
				binaryVars.add(intVar);
				lowerBounds.put(intVar, 0.0);
				upperBounds.put(intVar, 1.0);
			} else {
				integerVars.add(intVar);
			}
		}

		// Check lower <= upper bounds consistency
		for (Map.Entry<String, Integer> entry : varIndex.entrySet()) {
			String vName = entry.getKey();
			Double lb = lowerBounds.get(vName);
			Double ub = upperBounds.get(vName);
			if (lb != null && ub != null && lb > ub) {
				throw new ParseException(RB.format("it.ssc.pl.milp.Var.msg1", lb, ub) + " (" + vName + ")");
			}
		}
	}

	private void parseObjSense(String sense, int lineNum) {
		String s = sense.trim().toUpperCase();
		if (s.startsWith("MAX")) {
			this.goalType = GoalType.MAX;
		} else if (s.startsWith("MIN")) {
			this.goalType = GoalType.MIN;
		}
	}

	private void parseRowsLine(String line, int lineNum) throws LPException {
		String[] tokens = line.split("\\s+");
		if (tokens.length < 2) {
			throw new ParseException(RB.format("org.ssclab.pl.milp.mps.msg1", lineNum, line));
		}
		String type = tokens[0].toUpperCase();
		String rowName = tokens[1];

		if (!type.equals("N") && !type.equals("L") && !type.equals("G") && !type.equals("E")) {
			throw new ParseException(RB.format("org.ssclab.pl.milp.mps.msg4", type, lineNum));
		}

		if (rowTypes.containsKey(rowName)) {
			throw new ParseException(RB.format("org.ssclab.pl.milp.mps.msg9", rowName, lineNum));
		}

		rowTypes.put(rowName, type);
		matrixA.put(rowName, new HashMap<>());

		// First N row encountered is default objective function
		if (type.equals("N") && objectiveRowName == null) {
			objectiveRowName = rowName;
		}
	}

	private boolean parseColumnsLine(String line, boolean inIntegerBlock, int lineNum) throws LPException {
		String[] tokens = line.split("\\s+");
		if (tokens.length == 0) return inIntegerBlock;

		// Check for MARKER card:
		// Can be: MARK0000 'MARKER' 'INTORG' or MARK0000 MARKER INTORG or 'MARKER' 'INTORG'
		boolean isMarker = false;
		String markerAction = null;

		for (int i = 0; i < tokens.length; i++) {
			String t = stripQuotes(tokens[i]).toUpperCase();
			if (t.equals("MARKER")) {
				isMarker = true;
			} else if (t.equals("INTORG")) {
				markerAction = "INTORG";
			} else if (t.equals("INTEND")) {
				markerAction = "INTEND";
			}
		}

		if (isMarker) {
			if ("INTORG".equals(markerAction)) {
				this.isMilp = true;
				return true;
			} else if ("INTEND".equals(markerAction)) {
				return false;
			}
			return inIntegerBlock;
		}

		if (tokens.length < 3) {
			throw new ParseException(RB.format("org.ssclab.pl.milp.mps.msg1", lineNum, line));
		}

		String colName = tokens[0];

		// Register variable name if first time seen
		if (!varIndex.containsKey(colName)) {
			varIndex.put(colName, varIndex.size());
		}

		if (inIntegerBlock) {
			intorgVars.add(colName);
			this.isMilp = true;
		}

		// Read pairs (rowName, value)
		for (int i = 1; i + 1 < tokens.length; i += 2) {
			String rowName = tokens[i];
			double value = parseDouble(tokens[i + 1], lineNum);

			if (!rowTypes.containsKey(rowName)) {
				throw new ParseException(RB.format("org.ssclab.pl.milp.mps.msg5", rowName, lineNum));
			}

			matrixA.get(rowName).put(colName, value);
		}

		return inIntegerBlock;
	}

	private void parseRHSLine(String line, int lineNum) throws LPException {
		String[] tokens = line.split("\\s+");
		if (tokens.length < 2) {
			throw new ParseException(RB.format("org.ssclab.pl.milp.mps.msg1", lineNum, line));
		}

		int startIndex;
		String setName = null;

		// Check if first token is already a known rowName (meaning RHS set name is omitted)
		if (rowTypes.containsKey(tokens[0])) {
			startIndex = 0;
		} else {
			setName = tokens[0];
			startIndex = 1;
		}

		// Select only the first active RHS set encountered
		if (setName != null) {
			if (activeRhsSet == null) {
				activeRhsSet = setName;
			} else if (!activeRhsSet.equals(setName)) {
				// Skip different RHS set
				return;
			}
		}

		for (int i = startIndex; i + 1 < tokens.length; i += 2) {
			String rowName = tokens[i];
			double value = parseDouble(tokens[i + 1], lineNum);

			if (!rowTypes.containsKey(rowName)) {
				throw new ParseException(RB.format("org.ssclab.pl.milp.mps.msg6", rowName, lineNum));
			}

			rhsValues.put(rowName, value);
		}
	}

	private void parseRangesLine(String line, int lineNum) throws LPException {
		String[] tokens = line.split("\\s+");
		if (tokens.length < 2) {
			throw new ParseException(RB.format("org.ssclab.pl.milp.mps.msg1", lineNum, line));
		}

		int startIndex;
		String setName = null;

		if (rowTypes.containsKey(tokens[0])) {
			startIndex = 0;
		} else {
			setName = tokens[0];
			startIndex = 1;
		}

		if (setName != null) {
			if (activeRangeSet == null) {
				activeRangeSet = setName;
			} else if (!activeRangeSet.equals(setName)) {
				return;
			}
		}

		for (int i = startIndex; i + 1 < tokens.length; i += 2) {
			String rowName = tokens[i];
			double value = parseDouble(tokens[i + 1], lineNum);

			if (!rowTypes.containsKey(rowName)) {
				throw new ParseException(RB.format("org.ssclab.pl.milp.mps.msg6", rowName, lineNum));
			}

			rangeValues.put(rowName, value);
		}
	}

	private void parseBoundsLine(String line, int lineNum) throws LPException {
		String[] tokens = line.split("\\s+");
		if (tokens.length < 2) {
			throw new ParseException(RB.format("org.ssclab.pl.milp.mps.msg1", lineNum, line));
		}

		String boundType = tokens[0].toUpperCase();
		String setName = null;
		String colName;
		Double value = null;

		if (tokens.length == 2) {
			// e.g. FR X1 or BV X1
			colName = tokens[1];
		} else if (tokens.length == 3) {
			// Could be:
			// 1) boundType colName value (e.g. UP X1 4.0 without set name)
			// 2) boundType setName colName (e.g. FR BND X1 with set name, no value)
			if (isNumeric(tokens[2])) {
				colName = tokens[1];
				value = parseDouble(tokens[2], lineNum);
			} else {
				setName = tokens[1];
				colName = tokens[2];
			}
		} else {
			// tokens.length >= 4: boundType setName colName value
			setName = tokens[1];
			colName = tokens[2];
			value = parseDouble(tokens[3], lineNum);
		}

		// Select only first active Bound set encountered
		if (setName != null) {
			if (activeBoundSet == null) {
				activeBoundSet = setName;
			} else if (!activeBoundSet.equals(setName)) {
				return;
			}
		}

		// Register variable if not seen before
		if (!varIndex.containsKey(colName)) {
			varIndex.put(colName, varIndex.size());
		}

		switch (boundType) {
			case "LO": // Lower bound: x >= value
				if (value == null) throw new ParseException(RB.format("org.ssclab.pl.milp.mps.msg1", lineNum, line));
				lowerBounds.put(colName, value);
				break;
			case "UP": // Upper bound: x <= value
				if (value == null) throw new ParseException(RB.format("org.ssclab.pl.milp.mps.msg1", lineNum, line));
				upperBounds.put(colName, value);
				break;
			case "FX": // Fixed variable: x = value
				if (value == null) throw new ParseException(RB.format("org.ssclab.pl.milp.mps.msg1", lineNum, line));
				lowerBounds.put(colName, value);
				upperBounds.put(colName, value);
				break;
			case "FR": // Free variable: -inf < x < +inf
				freeVars.add(colName);
				lowerBounds.put(colName, Double.NEGATIVE_INFINITY);
				upperBounds.put(colName, Double.POSITIVE_INFINITY);
				break;
			case "MI": // Minus infinity lower bound: -inf < x <= (UP or 0)
				minusInfVars.add(colName);
				lowerBounds.put(colName, Double.NEGATIVE_INFINITY);
				break;
			case "PL": // Plus infinity upper bound: 0 <= x < +inf (default)
				upperBounds.put(colName, Double.POSITIVE_INFINITY);
				break;
			case "BV": // Binary variable: x in {0, 1}
				binaryVars.add(colName);
				lowerBounds.put(colName, 0.0);
				upperBounds.put(colName, 1.0);
				this.isMilp = true;
				break;
			case "UI": // Upper bound on integer variable
				if (value == null) throw new ParseException(RB.format("org.ssclab.pl.milp.mps.msg1", lineNum, line));
				upperBounds.put(colName, value);
				integerVars.add(colName);
				this.isMilp = true;
				break;
			case "LI": // Lower bound on integer variable
				if (value == null) throw new ParseException(RB.format("org.ssclab.pl.milp.mps.msg1", lineNum, line));
				lowerBounds.put(colName, value);
				integerVars.add(colName);
				this.isMilp = true;
				break;
			case "SC": // Semi-continuous variable
				if (value == null) throw new ParseException(RB.format("org.ssclab.pl.milp.mps.msg1", lineNum, line));
				upperBounds.put(colName, value);
				semicontVars.add(colName);
				this.isMilp = true;
				break;
			default:
				throw new ParseException(RB.format("org.ssclab.pl.milp.mps.msg7", boundType, lineNum));
		}
	}

	private void parseSosLine(String line, int lineNumber) throws LPException {
		String trimmed = line.trim();
		if (trimmed.isEmpty()) return;

		String[] tokens = trimmed.split("\\s+");
		String t0 = tokens[0].toUpperCase();

		// Check if this is a set declaration line: e.g. "S1 setname", "S2 setname", "SOS1 setname", "SOS2 setname"
		// Or "setname S1", "setname S2"
		boolean isSetHeader = false;
		String detectedType = null;
		String detectedName = null;

		if (t0.equals("S1") || t0.equals("SOS1") || t0.equals("S2") || t0.equals("SOS2")) {
			isSetHeader = true;
			detectedType = t0.contains("2") ? "S2" : "S1";
			detectedName = tokens.length > 1 ? tokens[1] : ("SOS_" + (sosGroups.size() + 1));
		} else if (tokens.length >= 2 && (tokens[1].equalsIgnoreCase("S1") || tokens[1].equalsIgnoreCase("SOS1") ||
				tokens[1].equalsIgnoreCase("S2") || tokens[1].equalsIgnoreCase("SOS2"))) {
			isSetHeader = true;
			detectedType = tokens[1].toUpperCase().contains("2") ? "S2" : "S1";
			detectedName = tokens[0];
		}

		if (isSetHeader) {
			finalizeCurrentSosGroup(lineNumber);
			this.currentSosType = detectedType;
			this.currentSosSetName = detectedName;
			this.currentSosMembers.clear();
			return;
		}

		// Member line: must be inside an open set
		if (this.currentSosType == null) {
			throw new ParseException(RB.format("org.ssclab.pl.milp.mps.msg18", lineNumber));
		}

		int i = 0;
		while (i < tokens.length) {
			String rawVarName = tokens[i];
			String varName = null;
			if (varIndex.containsKey(rawVarName)) {
				varName = rawVarName;
			} else if (varIndex.containsKey(rawVarName.toUpperCase())) {
				varName = rawVarName.toUpperCase();
			} else {
				throw new ParseException(RB.format("it.ssc.pl.milp.ScanConstraintFromString.msg15", rawVarName));
			}

			if (declaredSosVars.contains(varName)) {
				throw new ParseException(RB.format("it.ssc.pl.milp.ScanConstraintFromString.msg14", varName));
			}
			for (SosMember m : currentSosMembers) {
				if (m.varName.equals(varName)) {
					throw new ParseException(RB.format("it.ssc.pl.milp.ScanConstraintFromString.msg14", varName));
				}
			}

			double weight;
			if (i + 1 < tokens.length && isNumeric(tokens[i + 1])) {
				weight = parseDouble(tokens[i + 1], lineNumber);
				i += 2;
			} else {
				weight = (double) (currentSosMembers.size() + 1);
				i += 1;
			}

			currentSosMembers.add(new SosMember(varName, weight, lineNumber));
		}
	}

	private void finalizeCurrentSosGroup(int lineNumber) throws LPException {
		if (this.currentSosType == null) return;

		if (this.currentSosType.equals("S1")) {
			if (this.currentSosMembers.size() < 2) {
				throw new ParseException(RB.format("it.ssc.pl.milp.ScanConstraintFromString.msg19"));
			}
		} else if (this.currentSosType.equals("S2")) {
			if (this.currentSosMembers.size() < 3) {
				throw new ParseException(RB.format("it.ssc.pl.milp.ScanConstraintFromString.msg20"));
			}
		}

		// Sort members by weight ascending (stable sort)
		this.currentSosMembers.sort(new java.util.Comparator<SosMember>() {
			@Override
			public int compare(SosMember m1, SosMember m2) {
				return Double.compare(m1.weight, m2.weight);
			}
		});

		// Determine group type
		boolean allBinary = true;
		boolean allInteger = true;
		for (SosMember m : this.currentSosMembers) {
			boolean isBin = binaryVars.contains(m.varName) ||
				(intorgVars.contains(m.varName) && !integerVars.contains(m.varName) && !upperBounds.containsKey(m.varName) && !lowerBounds.containsKey(m.varName));
			boolean isInt = integerVars.contains(m.varName) || isBin;
			if (!isBin) allBinary = false;
			if (!isInt) allInteger = false;
		}

		SosGroup.TYPE_SOS_GROUP typeGroup;
		if (this.currentSosType.equals("S1")) {
			if (allBinary) typeGroup = SosGroup.TYPE_SOS_GROUP.SOS1_BIN;
			else if (allInteger) typeGroup = SosGroup.TYPE_SOS_GROUP.SOS1_INT;
			else typeGroup = SosGroup.TYPE_SOS_GROUP.SOS1;
		} else {
			if (allBinary) typeGroup = SosGroup.TYPE_SOS_GROUP.SOS2_BIN;
			else if (allInteger) typeGroup = SosGroup.TYPE_SOS_GROUP.SOS2_INT;
			else typeGroup = SosGroup.TYPE_SOS_GROUP.SOS2;
		}

		SosGroup group = new SosGroup(typeGroup);
		for (SosMember m : this.currentSosMembers) {
			Integer vIdx = varIndex.get(m.varName);
			group.addVar(m.varName, vIdx);
			declaredSosVars.add(m.varName);
		}

		this.sosGroups.add(group);
		this.isMilp = true;

		this.currentSosType = null;
		this.currentSosSetName = null;
		this.currentSosMembers.clear();
	}

	private double parseDouble(String s, int lineNum) throws LPException {
		try {
			String cleaned = s.trim().replace('D', 'E').replace('d', 'e');
			// Handle Fortran numbers like 1.2345-04 or 1.2345+04 without 'E'
			if (cleaned.matches("^[+-]?\\d+\\.?\\d*[+-]\\d+$")) {
				int idx = Math.max(cleaned.lastIndexOf('+'), cleaned.lastIndexOf('-'));
				if (idx > 0 && cleaned.charAt(idx - 1) != 'e' && cleaned.charAt(idx - 1) != 'E') {
					cleaned = cleaned.substring(0, idx) + "E" + cleaned.substring(idx);
				}
			}
			return Double.parseDouble(cleaned);
		} catch (NumberFormatException e) {
			throw new ParseException(RB.format("org.ssclab.pl.milp.mps.msg8", s, lineNum));
		}
	}

	private boolean isNumeric(String s) {
		if (s == null || s.isEmpty()) return false;
		try {
			String cleaned = s.trim().replace('D', 'E').replace('d', 'e');
			Double.parseDouble(cleaned);
			return true;
		} catch (NumberFormatException e) {
			return false;
		}
	}

	private String stripQuotes(String s) {
		if (s == null) return null;
		String trimmed = s.trim();
		if ((trimmed.startsWith("'") && trimmed.endsWith("'")) ||
			(trimmed.startsWith("\"") && trimmed.endsWith("\""))) {
			if (trimmed.length() >= 2) {
				return trimmed.substring(1, trimmed.length() - 1);
			}
		}
		return trimmed;
	}

	// ---- Getters for CreatePLProblem ----

	public String getProblemName() {
		return problemName;
	}

	public String getObjectiveRowName() {
		return objectiveRowName;
	}

	public GoalType getGoalType() {
		return goalType;
	}

	public LinkedHashMap<String, Integer> getVarIndex() {
		return varIndex;
	}

	public LinkedHashMap<String, String> getRowTypes() {
		return rowTypes;
	}

	public HashMap<String, HashMap<String, Double>> getMatrixA() {
		return matrixA;
	}

	public HashMap<String, Double> getRhsValues() {
		return rhsValues;
	}

	public HashMap<String, Double> getRangeValues() {
		return rangeValues;
	}

	public HashMap<String, Double> getUpperBounds() {
		return upperBounds;
	}

	public HashMap<String, Double> getLowerBounds() {
		return lowerBounds;
	}

	public HashSet<String> getFreeVars() {
		return freeVars;
	}

	public HashSet<String> getMinusInfVars() {
		return minusInfVars;
	}

	public HashSet<String> getIntegerVars() {
		return integerVars;
	}

	public HashSet<String> getBinaryVars() {
		return binaryVars;
	}

	public HashSet<String> getSemicontVars() {
		return semicontVars;
	}

	public ArrayList<SosGroup> getSosGroups() {
		return sosGroups;
	}

	public boolean isMilpProblem() {
		return isMilp || (sosGroups != null && !sosGroups.isEmpty());
	}
}
