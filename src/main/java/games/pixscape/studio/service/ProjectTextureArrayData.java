package games.pixscape.studio.service;

import com.badlogic.gdx.graphics.GL20;
import com.badlogic.gdx.graphics.TextureArrayData;

/** Allocates an unpublished array. Its owner uploads each layer before publishing it. Retains no pixels. */
final class ProjectTextureArrayData implements TextureArrayData {
    private final int size;
    private final int layers;
    private boolean prepared;

    ProjectTextureArrayData(int size, int layers) {
        this.size = size;
        this.layers = layers;
    }

    @Override
    public boolean isPrepared() {
        return prepared;
    }

    @Override
    public void prepare() {
        prepared = true;
    }

    @Override
    public void consumeTextureArrayData() {
        // TextureArray.load has allocated storage. The request owner fills it incrementally.
    }

    @Override
    public int getWidth() {
        return size;
    }

    @Override
    public int getHeight() {
        return size;
    }

    @Override
    public int getDepth() {
        return layers;
    }

    @Override
    public boolean isManaged() {
        return false;
    }

    @Override
    public int getInternalFormat() {
        return GL20.GL_RGBA;
    }

    @Override
    public int getGLType() {
        return GL20.GL_UNSIGNED_BYTE;
    }
}
