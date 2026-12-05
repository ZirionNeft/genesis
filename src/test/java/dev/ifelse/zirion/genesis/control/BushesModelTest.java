package dev.ifelse.zirion.genesis.control;

import com.google.gson.JsonParser;
import com.hypixel.hytale.server.core.asset.common.asset.FileCommonAsset;
import com.hypixel.hytale.server.core.asset.type.model.BlockyModelBoundsParser;
import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BushesModelTest {
    private static final Path MODEL = Path.of("src/main/resources/Common/Items/Armors/Genesis/Bushes.blockymodel");
    private static final Path TEXTURE = Path.of("src/main/resources/Common/Items/Armors/Genesis/Bushes_Texture.png");
    private static final Path SOURCE = Path.of("art/models/Bushes/Genesis_Bushes.bbmodel");

    @Test void nativeBoundsParserAcceptsTheFoliageModel() throws Exception {
        var asset = new FileCommonAsset(MODEL, MODEL.getFileName().toString(), Files.readAllBytes(MODEL));
        assertNotNull(BlockyModelBoundsParser.computeBounds(asset));
    }

    @Test void textureMatchesTheModelAtlas() throws Exception {
        var image = ImageIO.read(TEXTURE.toFile());
        assertNotNull(image);
        assertEquals(0, image.getWidth() % 32);
        assertEquals(0, image.getHeight() % 32);
    }

    @Test void blockbenchSourceKeepsEveryFoliageCardAsARotatedQuad() throws Exception {
        var source = JsonParser.parseString(Files.readString(SOURCE)).getAsJsonObject();
        var elements = source.getAsJsonArray("elements");
        assertTrue(elements.size() > 100);
        for (var element : elements) {
            var cube = element.getAsJsonObject();
            long textured = 0;
            for (var face : cube.getAsJsonObject("faces").entrySet()) {
                if (!face.getValue().getAsJsonObject().get("texture").isJsonNull()) textured++;
            }
            assertEquals(1, textured);
            assertFalse("[0,0,0]".equals(cube.getAsJsonArray("rotation").toString()));
        }
    }
}
