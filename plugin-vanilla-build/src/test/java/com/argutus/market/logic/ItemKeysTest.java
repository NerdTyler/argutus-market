package com.argutus.market.logic;
import org.junit.jupiter.api.Test; import static org.junit.jupiter.api.Assertions.*;
class ItemKeysTest {
    @Test void plainVanillaNameCanonicalizes(){ assertEquals("WHITE_WOOL", ItemKeys.keyOf("white_wool")); assertEquals("OAK_LOG", ItemKeys.keyOf("oak_log")); assertEquals("OAK_LOG", ItemKeys.keyOf("OAK_LOG")); }
    @Test void woolBridgesToWhiteWool(){ assertEquals("WHITE_WOOL", ItemKeys.keyOf("WOOL")); assertEquals("WHITE_WOOL", ItemKeys.keyOf("wool")); }
    @Test void minecraftNamespaceBridgesToVanillaForm(){ assertEquals("WHITE_WOOL", ItemKeys.keyOf("minecraft:white_wool")); assertEquals("OAK_LOG", ItemKeys.keyOf("MINECRAFT:OAK_LOG")); assertEquals("WHITE_WOOL", ItemKeys.keyOf("minecraft:wool")); }
    @Test void moddedKeyIsKeptAndLowercased(){ assertEquals("somefuturemod:widget", ItemKeys.keyOf("somefuturemod:widget")); assertEquals("somefuturemod:widget", ItemKeys.keyOf("SomeFutureMod:Widget")); }
    @Test void anyNamespaceResolvesTheSameWay(){ assertEquals("a:b", ItemKeys.keyOf("a:b")); assertEquals("create:brass_ingot", ItemKeys.keyOf("create:brass_ingot")); assertEquals("x:y:z", ItemKeys.keyOf("x:y:z")); }
    @Test void moddedVerdicts(){ assertTrue(ItemKeys.isModdedKey("somefuturemod:widget")); assertFalse(ItemKeys.isModdedKey("WHITE_WOOL")); assertFalse(ItemKeys.isModdedKey(ItemKeys.keyOf("minecraft:white_wool"))); assertFalse(ItemKeys.isModdedKey(null)); assertFalse(ItemKeys.isModdedKey("")); }
    @Test void blankAndNullAreEmpty(){ assertEquals("", ItemKeys.keyOf(null)); assertEquals("", ItemKeys.keyOf("  ")); }
    @Test void keyOfIsIdempotent(){ assertEquals(ItemKeys.keyOf("somefuturemod:widget"), ItemKeys.keyOf(ItemKeys.keyOf("somefuturemod:widget"))); assertEquals(ItemKeys.keyOf("white_wool"), ItemKeys.keyOf(ItemKeys.keyOf("white_wool"))); }
}
