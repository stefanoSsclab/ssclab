package org.ssclab.pl.milp.util;

import java.io.*;
import java.util.ArrayList;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.ssclab.i18n.RB;
import org.ssclab.pl.milp.ParseException;

public class CsvSplitter {
	public static void main(String[] args) throws ParseException {
		 String  pl_string = 
	                "min:  3Y +2x2   +4Z +7x4 +8X5       \n"+
	                "      5Y +2x2       +3X4      >= 9 \n"+
	                "      3Y + X2   + Z      +5X5  = 12 \n"+
	                "      6Y +3.0x2 +4Z +5X4      <= 124\n"+
	                "     0<=  Y +3x2       +3X4 +6X5 <= 854\n"+
	                "bnd1: 0 <= x1 <=5 , 0 <= x2 <= 5 \n"+
	                ". <=  z  <= . , x4 >=5 \n"+
	                "int x2,x3,x4";

		 
		try (BufferedReader originalReader = new BufferedReader(new StringReader(pl_string))) {

			// Converte lo StringWriter in un nuovo BufferedReader
			try (BufferedReader resultReader = splitterBounds(originalReader)) {
				String newLine;
				while ((newLine = resultReader.readLine()) != null) {
					System.out.println(newLine); // Stampa ogni nuova riga
				}
			}
		}	
		catch (IOException e) {
			e.printStackTrace();
		}
		
	}

	public static BufferedReader splitterBounds(BufferedReader originalReader) throws IOException,ParseException {
    	
		StringWriter stringWriter = new StringWriter() ;
		Pattern pattern_min =Pattern.compile("\\s*(\\p{Alpha}+\\w*\\s*:)?\\s*(((([+-]?)\\s*(\\d+\\.?\\d*|\\[([^\\[\\]]+?)\\]))|(\\.))\\s*<\\s*=)?\\s*(\\p{Alpha}+\\w*)\\s*(<\\s*=\\s*((([+-]?)\\s*(\\d+\\.?\\d*|\\[([^\\[\\]]+?)\\]))|(\\.)))?\\s*");
		Pattern pattern_max =Pattern.compile("\\s*(\\p{Alpha}+\\w*\\s*:)?\\s*(((([+-]?)\\s*(\\d+\\.?\\d*|\\[([^\\[\\]]+?)\\]))|(\\.))\\s*>\\s*=)?\\s*(\\p{Alpha}+\\w*)\\s*(>\\s*=\\s*((([+-]?)\\s*(\\d+\\.?\\d*|\\[([^\\[\\]]+?)\\]))|(\\.)))?\\s*");
		Matcher matcher_min,matcher_max;
		String line;
        String[] tokens;
    	while ((line = originalReader.readLine()) != null) {
    		if(line.matches("(.+)((<\\s*=)|(>\\s*=)|(=))(.+)")) { 
    			// Suddivide la riga in token separati da virgole
    			if (line.endsWith(",")) {
    				 throw new ParseException(RB.getString("it.ssc.pl.milp.ScanConstraintFromString.msg1")+" "+line+"");
    			}
	            //tokens = line.split(",");
    			tokens=splitOutsideBrackets(line);
	            for (String token : tokens) {
	                // Scrive ogni token come una nuova riga nello StringWriter
	            	if(tokens.length > 1 ) {
	            		
	            		matcher_min = pattern_min.matcher(token);
	            		matcher_max = pattern_max.matcher(token);
	            		
	            		//System.out.println("entrato:"+token); // Stampa ogni nuova riga
		            	if (matcher_min.matches()) {
		        			//non sono presenti tutti i controlli, altri controlli li fa quando lo elabora
		            		//System.out.println("MIN:"+token);
		            		if(matcher_min.group(1)==null && matcher_min.group(9)==null) {
		            			 //System.out.println("ERRORE");
		            			 throw new ParseException(RB.getString("it.ssc.pl.milp.ScanConstraintFromString.msg1")+" "+line+"");
		            		}
		        		}
		        		//pattern per identificare uppur o lower del tipo  "nome_upper: a>= x >= b"  , anche con a o b mancanti 
		        		else if (matcher_max.matches()) {
		        			//non sono presenti tutti i controlli, altri controlli li fa quando lo elabora
		        			//System.out.println("MAX:"+token);
		        			if(matcher_max.group(1)==null && matcher_max.group(9)==null) {
		            			 //System.out.println("ERRORE");
		            			 throw new ParseException(RB.getString("it.ssc.pl.milp.ScanConstraintFromString.msg1")+" "+line+"");
		            		}
		        		}	            	
		        		else {
		        			throw new ParseException(RB.getString("it.ssc.pl.milp.ScanConstraintFromString.msg1")+" "+line+"");
		        		}
	            	}	
	                stringWriter.write(token+System.lineSeparator());
	            }
    		}
    		else  stringWriter.write(line+System.lineSeparator());
        }

       originalReader.close();
       //Converte lo StringWriter in un nuovo BufferedReader
       return new BufferedReader(new StringReader(stringWriter.toString())); 
	
    }
	

    public static BufferedReader splitterBoundsAndDouble(BufferedReader originalReader) throws IOException,ParseException {
    	
		StringWriter stringWriter = new StringWriter() ;
		Pattern pattern_bound_min = Pattern.compile("\\s*(\\p{Alpha}+\\w*\\s*:)?\\s*(((([+-]?)\\s*(\\d+\\.?\\d*|\\[([^\\[\\]]+?)\\]))|(\\.))\\s*<\\s*=)?\\s*(\\p{Alpha}+\\w*)\\s*(<\\s*=\\s*((([+-]?)\\s*(\\d+\\.?\\d*|\\[([^\\[\\]]+?)\\]))|(\\.)))?\\s*");
		Pattern pattern_bound_max = Pattern.compile("\\s*(\\p{Alpha}+\\w*\\s*:)?\\s*(((([+-]?)\\s*(\\d+\\.?\\d*|\\[([^\\[\\]]+?)\\]))|(\\.))\\s*>\\s*=)?\\s*(\\p{Alpha}+\\w*)\\s*(>\\s*=\\s*((([+-]?)\\s*(\\d+\\.?\\d*|\\[([^\\[\\]]+?)\\]))|(\\.)))?\\s*");
		Pattern pattern_double_le = Pattern.compile("\\s*(\\p{Alpha}+\\w*\\s*:)?(.+)(<\\s*=)(.+)(<\\s*=)(.+)");
		Pattern pattern_double_ge = Pattern.compile("\\s*(\\p{Alpha}+\\w*\\s*:)?(.+)(>\\s*=)(.+)(>\\s*=)(.+)");
        String line;
        String[] tokens;
        Matcher matcher_double;
    	while ((line = originalReader.readLine()) != null) {
    		if(line.matches("(.+)((<\\s*=)|(>\\s*=)|(=))(.+)")) {
    			if (line.contains(",")) {
    				// Suddivide la riga di bound separata da virgole
    				//tokens = line.split(",");
    				tokens=splitOutsideBrackets(line);
    				for (String token : tokens) {
    					stringWriter.write(token+System.lineSeparator());
    				}
    			}
    			else if (pattern_bound_min.matcher(line).matches() || pattern_bound_max.matcher(line).matches()) {
    				stringWriter.write(line+System.lineSeparator());
    			}
    			else if ((matcher_double = pattern_double_le.matcher(line)).matches() ||
    					 (matcher_double = pattern_double_ge.matcher(line)).matches()) {
    				String gruppo1=matcher_double.group(1); 
    				if(gruppo1==null) gruppo1="";
    				String left=ensureLeadingSign(matcher_double.group(2));
    				String op1=matcher_double.group(3);
    				String middle=ensureLeadingSign(matcher_double.group(4));
    				String op2=matcher_double.group(5);
    				String right=ensureLeadingSign(matcher_double.group(6));
    				
    				// Ensure both halves are parsed as linear constraints rather than variable bounds
    				String vincolo_1=gruppo1+left+" "+op1+" "+middle;
    				String vincolo_2=gruppo1+middle+" "+op2+" "+right;
    				    				 
    				stringWriter.write(vincolo_1+System.lineSeparator());
    				stringWriter.write(vincolo_2+System.lineSeparator());
    			}
    			else {
    				stringWriter.write(line+System.lineSeparator());
    			}
    		}
    		else  stringWriter.write(line+System.lineSeparator());
        }
       originalReader.close();
       //Converte lo StringWriter in un nuovo BufferedReader
       return new BufferedReader(new StringReader(stringWriter.toString())); 
    }

    private static String ensureLeadingSign(String expr) {
    	String trimmed = expr.trim();
    	if(!trimmed.isEmpty() && !trimmed.startsWith("+") && !trimmed.startsWith("-")) {
    		//Commentato per provare a rendere anche i vincoli 3 <= x>= t 3 lower bound
    		return "+" + trimmed;
    	}
    	return trimmed;
    }
    
    private static String[] splitOutsideBrackets(String line) {
	    if (line == null) {
	        return null;
	    }

	    ArrayList<String> parts = new ArrayList<>();
	    int depth = 0;
	    int start = 0;

	    for (int i = 0; i < line.length(); i++) {
	        char c = line.charAt(i);
	        if (c == '[') {
	            depth++;
	        } else if (c == ']' && depth > 0) {
	            depth--;
	        } else if (c == ',' && depth == 0) {
	            parts.add(line.substring(start, i));
	            start = i + 1;
	        }
	    }

	    parts.add(line.substring(start));
	    return parts.toArray(new String[0]);
	}
}
