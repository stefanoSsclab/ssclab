package org.ssclab.pl.milp;


import java.util.ArrayList;
import java.util.PriorityQueue;

import org.ssclab.pl.milp.ObjectiveFunction.TARGET_FO;
import org.ssclab.pl.milp.util.MILPThreadsNumber;

 final class TreeV3 {
	private PriorityQueue<MilpManager> queue ;
	private TARGET_FO target;

	public TreeV3(TARGET_FO target) {
		this.target=target;
		// Strategia Best-First con tie-breaking per profondita':
		// a parita' di bound, si preferisce il nodo piu' profondo (Best-First + Depth bias).
		if (target==TARGET_FO.MAX) {
			queue = new PriorityQueue<MilpManager>((e, o) -> {
				int cmp = e.compareTo(o);
				if (cmp != 0) return cmp;
				return Integer.compare(o.getDepth(), e.getDepth()); // piu' profondo prima
			});
		}
		else {
			queue = new PriorityQueue<MilpManager>((e, o) -> {
				int cmp = -e.compareTo(o);
				if (cmp != 0) return cmp;
				return Integer.compare(o.getDepth(), e.getDepth()); // piu' profondo prima
			});
		}
	}
	
	public MilpManager getMilpBestUP() { 
		return queue.poll();
	}
	
	public ArrayList<MilpManager> getMilpBestUP(MILPThreadsNumber threadNumber) { 
		int num_lp=0;
		ArrayList<MilpManager> list_best=new ArrayList<MilpManager> ();
		while(!queue.isEmpty() && num_lp!=threadNumber.getNumLp()) { 
			list_best.add(queue.poll());
			num_lp++;
		}
		return list_best;
	}
	
	public boolean isEmpty() { 
		return queue.isEmpty();
	}
	
	public void addNode(MilpManager milp) {
		queue.add(milp);
	}
	
	
	public void deleteNodeWhitUPnotValide(double lb) {
		if (target==TARGET_FO.MAX) queue.removeIf(e -> e.getOptimumValue() <=lb);
		else queue.removeIf(e -> e.getOptimumValue() >=lb);
	}
	
	/*
	
	public void deleteNodeWhitUPnotValide(double lb,double tollerance) {
		if (target==TARGET_FO.MAX) queue.removeIf(e -> e.getOptimumValue() <=(lb+tollerance));
		else queue.removeIf(e -> e.getOptimumValue() >=(lb-tollerance));
	}
	 * 
	 */
	
}

