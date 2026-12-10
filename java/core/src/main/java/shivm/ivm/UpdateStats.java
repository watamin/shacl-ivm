package shivm.ivm;

/** Per-update accounting used by the evaluation (cover size, work, time split). */
public final class UpdateStats {
    public int requested, effective;
    /** Owners recomputed or removed (|D_S| summed over top shapes). */
    public long cover;
    /** Owners whose result multiset actually changed (the minimal dirty set; cover precision = changedOwners / cover). */
    public long changedOwners;
    public long ownerEvals, cacheRefreshes, cacheChanges, configs, targetsEntered, targetsLeft;
    public long nsDelta, nsRefresh, nsTop, nsTotal;
    /** Part of nsTop spent computing covers and target candidates (the rest is owner re-evaluation). */
    public long nsCover;
    /** Report delta of the update: results added and removed (multiset counts). */
    public long resultsAdded, resultsRemoved;
    /** True when the batch was handled by the recomputation fallback. */
    public boolean fallback;
    /** Top shapes recomputed by the router in this update. */
    public long recomputedShapes;

    @Override public String toString() {
        return "eff=" + effective + " cover=" + cover + " evals=" + ownerEvals + " refresh=" + cacheRefreshes
                + " cfg=" + configs + " +T=" + targetsEntered + " -T=" + targetsLeft + " ns=" + nsTotal;
    }
}
