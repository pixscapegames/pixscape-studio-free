package games.pixscape.studio.asset;

/**
 * Studio-authored clip definition owned by an {@link AnimationAssetMeta}.
 */
public final class AnimationClipMeta {
    public int start;
    public int end;
    public boolean flipX;
    /** Paired source pixels from the untrimmed bottom left. Null selects the frame center. */
    public Float anchorX;
    public Float anchorY;

    public AnimationClipMeta() {
    }

    public AnimationClipMeta(int start, int end) {
        this.start = start;
        this.end = end;
    }

    public AnimationClipMeta copy() {
        AnimationClipMeta copy = new AnimationClipMeta(start, end);
        copy.flipX = flipX;
        copy.anchorX = anchorX;
        copy.anchorY = anchorY;
        return copy;
    }
}
