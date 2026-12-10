package com.playmonumenta.common.zones;

import com.playmonumenta.common.utils.VectorUtils;
import java.io.PrintStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.bukkit.Axis;
import org.bukkit.util.BoundingBox;
import org.bukkit.util.Vector;
import org.dynmap.markers.MarkerSet;
import org.jetbrains.annotations.Nullable;

public class ZoneTreeParent extends ZoneTreeBase {
	private static class ParentData {
		public int mPriority;
		public Axis mAxis;
		public double mPivot;
		public double mMidMin;
		public double mMidMax;
		public final List<ZoneFragment> mLess = new ArrayList<>();
		public final List<ZoneFragment> mMid = new ArrayList<>();
		public final List<ZoneFragment> mMore = new ArrayList<>();

		protected ParentData(Axis axis) {
			mAxis = axis;
		}
	}

	// The axis this node is split over.
	private final Axis mAxis;
	// The pivot for mMore/mLess
	private final double mPivot;
	// Lowest/highest value for this node and its children; allows returning null early
	private final double mMin;
	private final double mMax;
	// Branch that is Less/More than pivot
	private final ZoneTreeBase mLess;
	private final ZoneTreeBase mMore;

	// Some zones may overlap the pivot
	// Min coordinate of middle zones
	private final double mMidMin;
	// Max coordinate of middle zones
	private final double mMidMax;
	// Branch that contains the pivot
	private final ZoneTreeBase mMid;

	private static final Axis[] AXIS_ORDER = {Axis.X, Axis.Z, Axis.Y};

	public ZoneTreeParent(List<ZoneFragment> zones) throws Exception {
		/*
		 * Local class is used to get best balance without
		 * exposing incomplete results or creating tree nodes.
		 */

		mFragmentCount = zones.size();

		Vector minVector = zones.getFirst().minCorner();
		Vector maxVector = zones.getFirst().maxCornerExclusive();

		// Default is an impossibly worst case scenario, so it will never be chosen.
		ParentData bestSplit = new ParentData(Axis.Y);
		bestSplit.mPriority = mFragmentCount;
		int sufficientPriority = mFragmentCount / 2;

		// The median lower or upper edge on some axis is almost always a sufficient pivot
		for (Axis axis : AXIS_ORDER) {
			for (double pivot : medianPivots(zones, axis)) {
				ParentData testSplit = split(zones, axis, pivot);
				if (testSplit.mPriority < bestSplit.mPriority) {
					bestSplit = testSplit;
				}
			}
		}

		findSufficientPivot:
		for (ZoneFragment pivotZone : zones) {
			if (bestSplit.mPriority <= sufficientPriority) {
				break;
			}
			for (Axis axis : AXIS_ORDER) {
				double[] possiblePivots = {
					VectorUtils.vectorAxis(pivotZone.minCorner(), axis),
					VectorUtils.vectorAxis(pivotZone.maxCornerExclusive(), axis)
				};
				for (double pivot : possiblePivots) {
					ParentData testSplit = split(zones, axis, pivot);
					if (testSplit.mPriority < bestSplit.mPriority) {
						bestSplit = testSplit;
						if (bestSplit.mPriority <= sufficientPriority) {
							break findSufficientPivot;
						}
					}
				}
			}
		}

		for (ZoneFragment pivotZone : zones) {
			minVector = Vector.getMinimum(minVector, pivotZone.minCorner());
			maxVector = Vector.getMaximum(maxVector, pivotZone.maxCornerExclusive());
		}

		// This is the answer we want. Copy values to self.
		mAxis = bestSplit.mAxis;
		mMin = VectorUtils.vectorAxis(minVector, mAxis);
		mMax = VectorUtils.vectorAxis(maxVector, mAxis);
		mPivot = bestSplit.mPivot;
		mMidMin = bestSplit.mMidMin;
		mMidMax = bestSplit.mMidMax;

		if (bestSplit.mPriority >= mFragmentCount) {
			/*
			 * The priority of our best case scenario is equal to or worse than our worst case.
			 *
			 * This should only occur if two zone fragments overlap, which is prevented by earlier
			 * sections of code. If this occurs, then somehow zone fragments are not being divided
			 * or handled properly.
			 */
			StringBuilder message = new StringBuilder("A serious plugin error has occurred. Zones involved:");
			for (ZoneFragment zone : zones) {
				message.append("\n- ").append(zone.toString());
			}
			throw new Exception(message.toString());
		} else {
			mLess = createZoneTree(bestSplit.mLess);
			mMid = createZoneTree(bestSplit.mMid);
			mMore = createZoneTree(bestSplit.mMore);
		}
	}

	/*
	 * Returns the median lower edge and the median upper edge of the zones on this axis.
	 */
	private static double[] medianPivots(List<ZoneFragment> zones, Axis axis) {
		int count = zones.size();
		double[] mins = new double[count];
		double[] maxes = new double[count];
		for (int i = 0; i < count; i++) {
			ZoneFragment zone = zones.get(i);
			mins[i] = VectorUtils.vectorAxis(zone.mPosition, axis);
			maxes[i] = mins[i] + VectorUtils.vectorAxis(zone.mSize, axis);
		}
		Arrays.sort(mins);
		Arrays.sort(maxes);
		return new double[] {maxes[count / 2], mins[count / 2]};
	}

	/*
	 * Sorts the fragments into less, middle and more around the pivot, and scores the split.
	 */
	private static ParentData split(List<ZoneFragment> zones, Axis axis, double pivot) {
		ParentData result = new ParentData(axis);
		result.mPivot = pivot;
		result.mMidMin = Double.MAX_VALUE;
		result.mMidMax = Double.MIN_VALUE;

		for (ZoneFragment zone : zones) {
			double min = VectorUtils.vectorAxis(zone.mPosition, axis);
			double max = min + VectorUtils.vectorAxis(zone.mSize, axis);
			if (pivot >= max) {
				result.mLess.add(zone);
			} else if (pivot >= min) {
				result.mMidMin = Math.min(result.mMidMin, min);
				result.mMidMax = Math.max(result.mMidMax, max);
				result.mMid.add(zone);
			} else {
				result.mMore.add(zone);
			}
		}

		result.mPriority = Math.max(result.mLess.size(), result.mMore.size());
		result.mPriority = Math.max(result.mPriority, result.mMid.size());
		return result;
	}

	@Override
	protected void invalidate() {
		mLess.invalidate();
		mMid.invalidate();
		mMore.invalidate();
	}

	@Override
	public Set<ZoneFragment> getZoneFragments(BoundingBox bb) {
		Set<ZoneFragment> result = new HashSet<>();
		double bbMin = VectorUtils.vectorAxis(bb.getMin(), mAxis);
		double bbMax = VectorUtils.vectorAxis(bb.getMax(), mAxis);
		if (bbMin < mPivot && bbMax > mMin) {
			result.addAll(mLess.getZoneFragments(bb));
		}
		if (bbMin < mMidMax && bbMax > mMidMin) {
			result.addAll(mMid.getZoneFragments(bb));
		}
		if (bbMin < mMax && bbMax > mPivot) {
			result.addAll(mMore.getZoneFragments(bb));
		}
		return result;
	}

	@Override
	public @Nullable ZoneFragment getZoneFragment(Vector loc) {
		if (loc == null) {
			return null;
		}

		@Nullable ZoneFragment result;
		double test = VectorUtils.vectorAxis(loc, mAxis);

		// If the test point is outside this node, return null immediately.
		if (test < mMin || test >= mMax) {
			return null;
		}

		// Check zones that don't overlap the pivot first
		if (test > mPivot) {
			result = mMore.getZoneFragment(loc);
		} else {
			result = mLess.getZoneFragment(loc);
		}

		// If a result is not found, check zones that overlap the pivot
		if (result == null && mMidMin <= test && test < mMidMax) {
			result = mMid.getZoneFragment(loc);
		}

		return result;
	}

	@Override
	public int maxDepth() {
		return 1 + Math.max(mLess.maxDepth(),
			Math.max(mMid.maxDepth(),
				mMore.maxDepth()));
	}

	@Override
	protected int totalDepth() {
		int result = fragmentCount();
		result += mLess.totalDepth();
		result += mMid.totalDepth();
		result += mMore.totalDepth();
		return result;
	}

	@Override
	protected void refreshDynmapTree(MarkerSet markerSet, int parentR, int parentG, int parentB) {
		mLess.refreshDynmapTree(markerSet,
			(parentR + 255)/2,
			parentG/2,
			parentB/2);
		mMid.refreshDynmapTree(markerSet,
			parentR/2,
			(parentG + 255)/2,
			parentB/2);
		mMore.refreshDynmapTree(markerSet,
			parentR/2,
			parentG/2,
			(parentB + 255)/2);
	}

	@Override
	public String toString() {
		return ("(ZoneTreeParent(<List<ZoneFragment>>): "
		        + "mAxis=" + mAxis.toString() + ", "
		        + "mPivot=" + mPivot + ", "
		        + "mMin=" + mMin + ", "
		        + "mMax=" + mMax + ", "
		        + "mLess=<ZoneTreeBase>, "
		        + "mMore=<ZoneTreeBase>, "
		        + "mMidMin=" + mMidMin + ", "
		        + "mMidMax=" + mMidMax + ", "
		        + "mMid=<ZoneTreeBase>)");
	}

	@Override
	protected void print(PrintStream out, String indentation) {
		out.println("node (axis=" + mAxis + ", pivot=" + mPivot + "):");
		out.print(indentation + "|-less: ");
		mLess.print(out, indentation + "| ");
		out.print(indentation + "|-mid: ");
		mMid.print(out, indentation + "| ");
		out.print(indentation + "|-more: ");
		mMore.print(out, indentation + "| ");
	}
}
