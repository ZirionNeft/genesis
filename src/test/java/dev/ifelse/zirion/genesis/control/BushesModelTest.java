package dev.ifelse.zirion.genesis.control;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.hypixel.hytale.server.core.asset.common.asset.FileCommonAsset;
import com.hypixel.hytale.server.core.asset.type.model.BlockyModelBoundsParser;
import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BushesModelTest {
    private static final Path COMMON = Path.of("src/main/resources/Common");
    private static final Path MODEL = Path.of("src/main/resources/Common/Items/Armors/Genesis/Bushes.blockymodel");
    private static final Path TEXTURE = Path.of("src/main/resources/Common/Items/Armors/Genesis/Bushes_Texture.png");
    private static final Path SOURCE = Path.of("art/models/Bushes/Genesis_Bushes.bbmodel");

    @Test void nativeBoundsParserAcceptsTheFoliageModel() throws Exception {
        var asset = new FileCommonAsset(MODEL, MODEL.getFileName().toString(), Files.readAllBytes(MODEL));
        assertNotNull(BlockyModelBoundsParser.computeBounds(asset));
    }

    @Test void itemIconMatchesVanillaInventoryIconSize() throws Exception {
        var item = Path.of("src/main/resources/Server/Item/Items/Genesis/Genesis_Bushes.json");
        var definition = JsonParser.parseString(Files.readString(item)).getAsJsonObject();
        var icon = ImageIO.read(COMMON.resolve(definition.get("Icon").getAsString()).toFile());
        assertNotNull(icon);
        assertEquals(64, icon.getWidth());
        assertEquals(64, icon.getHeight());
        assertTrue(icon.getColorModel().hasAlpha());
    }

    @Test void camouflageIsDeclaredAsAnArmorStatModifier() throws Exception {
        var item = JsonParser.parseString(Files.readString(
                Path.of("src/main/resources/Server/Item/Items/Genesis/Genesis_Bushes.json"))).getAsJsonObject();
        assertEquals(50, item.get("MaxDurability").getAsInt());
        var modifier = item.getAsJsonObject("Armor").getAsJsonObject("StatModifiers")
                .getAsJsonArray(BushDetectionFilter.DETECTION_RANGE_STAT).get(0).getAsJsonObject();
        assertEquals(-25, modifier.get("Amount").getAsInt());
        assertEquals("Additive", modifier.get("CalculationType").getAsString());
        var stamina = item.getAsJsonObject("Armor").getAsJsonObject("StatModifiers")
                .getAsJsonArray("Stamina").get(0).getAsJsonObject();
        assertEquals(1, stamina.get("Amount").getAsInt());
        assertEquals("Additive", stamina.get("CalculationType").getAsString());
        var projectile = item.getAsJsonObject("Armor").getAsJsonObject("DamageResistance")
                .getAsJsonArray("Projectile").get(0).getAsJsonObject();
        assertEquals(0.2, projectile.get("Amount").getAsDouble());
        assertEquals("Percent", projectile.get("CalculationType").getAsString());
        var stat = JsonParser.parseString(Files.readString(Path.of(
                "src/main/resources/Server/Entity/Stats/Genesis_DetectionRange.json"))).getAsJsonObject();
        assertEquals(100, stat.get("Max").getAsInt());
        for (var language : Set.of("en-US", "ru-RU")) {
            var translations = Files.readString(Path.of("src/main/resources/Server/Languages", language, "client.lang"));
            assertTrue(translations.contains("itemTooltip.stats." + BushDetectionFilter.DETECTION_RANGE_STAT + " = "));
            assertTrue(translations.contains("{value}%"));
        }
    }

    @Test void stealthOverlayMatchesTheViewportAndLeavesTheCenterClear() throws Exception {
        var overlay = ImageIO.read(COMMON.resolve("ScreenEffects/Genesis_Bush_Stealth.png").toFile());
        assertNotNull(overlay);
        assertEquals(overlay.getWidth() * 9, overlay.getHeight() * 16);
        assertEquals(0, overlay.getRGB(overlay.getWidth() / 2, overlay.getHeight() / 2) >>> 24);
    }

    @Test void exportKeepsPlayerPiecesAndMatchesTheBlockbenchAtlas() throws Exception {
        var source = JsonParser.parseString(Files.readString(SOURCE)).getAsJsonObject();
        var exported = JsonParser.parseString(Files.readString(MODEL)).getAsJsonObject();
        var nodes = exported.getAsJsonArray("nodes").asList().stream()
                .flatMap(BushesModelTest::flatten).toList();
        var pieces = nodes.stream()
                .filter(node -> settings(node).has("isPiece") && settings(node).get("isPiece").getAsBoolean())
                .map(node -> node.get("name").getAsString())
                .collect(Collectors.toSet());
        assertEquals(Set.of("Pelvis", "Belly", "Chest"), pieces);

        var image = ImageIO.read(TEXTURE.toFile());
        assertNotNull(image);
        assertEquals(0, image.getWidth() % 32);
        assertEquals(0, image.getHeight() % 32);
        assertEquals(image.getWidth(), source.getAsJsonObject("resolution").get("width").getAsInt());
        assertEquals(image.getHeight(), source.getAsJsonObject("resolution").get("height").getAsInt());

        var elements = source.getAsJsonArray("elements");
        var cardNodes = nodes.stream()
                .filter(node -> node.getAsJsonObject("shape").get("type").getAsString().equals("quad"))
                .collect(Collectors.toMap(node -> node.get("name").getAsString().split("--C")[0],
                        Function.identity()));
        assertEquals(elements.size(), cardNodes.size());
        for (var element : elements.asList()) {
            var card = element.getAsJsonObject();
            var name = card.get("name").getAsString();
            var quad = cardNodes.get(name);
            assertNotNull(quad, name);
            assertTrue(quad.getAsJsonObject("shape").get("doubleSided").getAsBoolean(), name);

            var uv = card.getAsJsonObject("faces").getAsJsonObject("south").getAsJsonArray("uv");
            int u0 = uv.get(0).getAsInt();
            int v0 = uv.get(1).getAsInt();
            int u1 = uv.get(2).getAsInt();
            int v1 = uv.get(3).getAsInt();
            assertTrue(Math.min(u0, u1) >= 0 && Math.max(u0, u1) <= image.getWidth(), name);
            assertTrue(v0 >= 0 && v1 <= image.getHeight(), name);
            // Blockymodel reads UV size from the quad itself; stretch is applied to geometry.
            var size = settings(quad).getAsJsonObject("size");
            assertEquals(Math.abs(u1 - u0), size.get("x").getAsInt(), name);
            assertEquals(v1 - v0, size.get("y").getAsInt(), name);
            var face = quad.getAsJsonObject("shape").getAsJsonObject("textureLayout").getAsJsonObject("front");
            var offset = face.getAsJsonObject("offset");
            assertEquals(u0, offset.get("x").getAsInt(), name);
            assertEquals(v0, offset.get("y").getAsInt(), name);
            assertEquals(u0 > u1, face.getAsJsonObject("mirror").get("x").getAsBoolean(), name);
        }
    }

    private static JsonObject settings(JsonObject node) {
        return node.getAsJsonObject("shape").getAsJsonObject("settings");
    }

    private static Stream<JsonObject> flatten(JsonElement element) {
        var node = element.getAsJsonObject();
        var children = node.getAsJsonArray("children");
        return children == null ? Stream.of(node)
                : Stream.concat(Stream.of(node), children.asList().stream().flatMap(BushesModelTest::flatten));
    }
}
