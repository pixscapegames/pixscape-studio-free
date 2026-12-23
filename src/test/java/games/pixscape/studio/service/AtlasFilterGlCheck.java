package games.pixscape.studio.service;

import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.graphics.GL20;
import com.badlogic.gdx.graphics.GL30;
import com.badlogic.gdx.graphics.GLTexture;
import games.pixscape.runtime.configuration.AtlasFilter;
import org.lwjgl.opengl.GL11;

import static org.junit.Assert.assertEquals;

public final class AtlasFilterGlCheck {
    private AtlasFilterGlCheck() {
    }

    public static void checkFilter(GLTexture texture, AtlasFilter min, AtlasFilter mag) {
        int target = texture.glTarget;
        int previous = GL11.glGetInteger(target == GL20.GL_TEXTURE_2D
                ? GL20.GL_TEXTURE_BINDING_2D : GL30.GL_TEXTURE_BINDING_2D_ARRAY);
        try {
            texture.bind();
            assertEquals(min == AtlasFilter.Nearest ? GL20.GL_NEAREST : GL20.GL_LINEAR,
                    GL11.glGetTexParameteri(target, GL20.GL_TEXTURE_MIN_FILTER));
            assertEquals(mag == AtlasFilter.Nearest ? GL20.GL_NEAREST : GL20.GL_LINEAR,
                    GL11.glGetTexParameteri(target, GL20.GL_TEXTURE_MAG_FILTER));
        } finally {
            Gdx.gl.glBindTexture(target, previous);
        }
    }
}
