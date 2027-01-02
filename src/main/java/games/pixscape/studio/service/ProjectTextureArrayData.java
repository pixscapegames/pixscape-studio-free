package games.pixscape.studio.service;

import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.graphics.GL20;
import com.badlogic.gdx.graphics.GL30;
import com.badlogic.gdx.graphics.Pixmap;
import com.badlogic.gdx.graphics.Texture;
import com.badlogic.gdx.graphics.TextureArray;
import com.badlogic.gdx.graphics.TextureArrayData;
import com.badlogic.gdx.utils.Array;
import com.badlogic.gdx.utils.BufferUtils;
import games.pixscape.runtime.render.InternalTextures;

/** Allocates an unpublished array. Its owner uploads each layer before publishing it. Retains no pixels. */
final class ProjectTextureArrayData implements TextureArrayData {
    private final int size;
    private final int layers;
    private boolean prepared;

    private ProjectTextureArrayData(int size, int layers) {
        this.size = size;
        this.layers = layers;
    }

    static TextureArray allocate(int size, int layers) {
        return new TextureArray(new ProjectTextureArrayData(size, layers)) {
            private final Object context = InternalTextures.contextToken();

            @Override
            public int getTextureObjectHandle() {
                return context == InternalTextures.contextToken() ? super.getTextureObjectHandle() : 0;
            }

            @Override
            public void dispose() {
                if (context == InternalTextures.contextToken()) {
                    super.dispose();
                } else {
                    glHandle = 0;
                }
            }
        };
    }

    /** Build an independent candidate. The active array is only ever attached for reading. */
    static TextureArray copyLayers(TextureArray active, Array<Pixmap> pixels, int[] from) {
        var gl = Gdx.gl30;
        int size = active.getWidth();
        var saved = BufferUtils.newIntBuffer(1);
        gl.glGetIntegerv(GL30.GL_READ_FRAMEBUFFER_BINDING, saved);
        int previous = saved.get(0);
        gl.glGetIntegerv(GL30.GL_TEXTURE_BINDING_2D_ARRAY, saved);
        int binding = saved.get(0);
        int read = gl.glGenFramebuffer();
        TextureArray next = null;
        try {
            next = allocate(size, pixels.size);
            next.setWrap(Texture.TextureWrap.ClampToEdge, Texture.TextureWrap.ClampToEdge);
            next.bind();
            gl.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, read);
            for (int layer = 0; layer < pixels.size; layer++) {
                Pixmap page = pixels.get(layer);
                if (page != null) {
                    gl.glTexSubImage3D(GL30.GL_TEXTURE_2D_ARRAY, 0, 0, 0, layer, size, size, 1,
                            page.getGLInternalFormat(), page.getGLType(), page.getPixels());
                } else {
                    gl.glFramebufferTextureLayer(GL30.GL_READ_FRAMEBUFFER, GL20.GL_COLOR_ATTACHMENT0,
                            active.getTextureObjectHandle(), 0, from[layer]);
                    if (gl.glCheckFramebufferStatus(GL30.GL_READ_FRAMEBUFFER) != GL20.GL_FRAMEBUFFER_COMPLETE)
                        throw new IllegalStateException("Cannot read installed WORLD layer " + from[layer]);
                    gl.glCopyTexSubImage3D(GL30.GL_TEXTURE_2D_ARRAY, 0, 0, 0, layer, 0, 0, size, size);
                }
                if (gl.glGetError() != GL20.GL_NO_ERROR)
                    throw new IllegalStateException("Cannot populate WORLD layer " + layer);
            }
            return next;
        } catch (RuntimeException | Error failure) {
            if (next != null) next.dispose();
            throw failure;
        } finally {
            gl.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, previous);
            gl.glDeleteFramebuffer(read);
            gl.glBindTexture(GL30.GL_TEXTURE_2D_ARRAY, binding);
        }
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
