package dev.bastionauth.core;

import net.minecraft.component.DataComponentTypes;
import net.minecraft.entity.EntityEquipment;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.inventory.Inventory;
import net.minecraft.inventory.SimpleInventory;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.screen.GenericContainerScreenHandler;
import net.minecraft.screen.ScreenHandlerType;
import net.minecraft.screen.SimpleNamedScreenHandlerFactory;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.text.Text;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Semantic 3x9 chest captcha: asks the player in Russian to click one item
 * out of 27 whose display names are all stripped to {@code "•"} so simple
 * bots cannot match by NBT/name.
 */
public final class GuiCaptcha {

    public record Challenge(String question, Item target, int targetSlot, List<Item> slots) {}

    private record Category(String question, Item[] items) {}

    private static final SecureRandom RNG = new SecureRandom();
    private static final int CATEGORY_COUNT = 30;

    private static final class ItemsHolder {
        private static final List<Category> CATEGORIES = List.of(
                new Category("Нажми на то, чем рубят дерево", new Item[]{Items.IRON_AXE, Items.STONE_AXE, Items.GOLDEN_AXE}),
                new Category("Нажми на плод, растущий на дубе", new Item[]{Items.APPLE}),
                new Category("Нажми на то, в чём носят воду", new Item[]{Items.BUCKET}),
                new Category("Нажми на то, чем освещают пещеру", new Item[]{Items.TORCH}),
                new Category("Нажми на то, на чём спят ночью", new Item[]{Items.RED_BED, Items.BLUE_BED, Items.WHITE_BED}),
                new Category("Нажми на инструмент для копки земли", new Item[]{Items.IRON_SHOVEL, Items.STONE_SHOVEL}),
                new Category("Нажми на инструмент для добычи камня", new Item[]{Items.IRON_PICKAXE, Items.STONE_PICKAXE}),
                new Category("Нажми на оружие для ближнего боя", new Item[]{Items.IRON_SWORD, Items.STONE_SWORD}),
                new Category("Нажми на оружие для стрельбы стрелами", new Item[]{Items.BOW}),
                new Category("Нажми на то, чем прикрываются от ударов", new Item[]{Items.SHIELD}),
                new Category("Нажми на прибор, ведущий к спавну", new Item[]{Items.COMPASS}),
                new Category("Нажми на прибор, показывающий время суток", new Item[]{Items.CLOCK}),
                new Category("Нажми на снасть для ловли рыбы", new Item[]{Items.FISHING_ROD}),
                new Category("Нажми на выпечку из пшеницы", new Item[]{Items.BREAD}),
                new Category("Нажми на инструмент для стрижки овец", new Item[]{Items.SHEARS}),
                new Category("Нажми на то, что читают", new Item[]{Items.BOOK}),
                new Category("Нажми на то, в чём ездят верхом на лошади", new Item[]{Items.SADDLE}),
                new Category("Нажми на блок, в котором плавят руду", new Item[]{Items.FURNACE}),
                new Category("Нажми на стол для крафта предметов", new Item[]{Items.CRAFTING_TABLE}),
                new Category("Нажми на ящик для хранения вещей", new Item[]{Items.CHEST}),
                new Category("Нажми на транспорт для плавания по воде", new Item[]{Items.OAK_BOAT, Items.BIRCH_BOAT}),
                new Category("Нажми на то, по чему лезут вверх по стене", new Item[]{Items.LADDER}),
                new Category("Нажми на то, чем поджигают костёр и портал", new Item[]{Items.FLINT_AND_STEEL}),
                new Category("Нажми на боеприпас для лука", new Item[]{Items.ARROW}),
                new Category("Нажми на предмет, который падает с курицы", new Item[]{Items.FEATHER}),
                new Category("Нажми на лакомство для приручения волка", new Item[]{Items.BONE}),
                new Category("Нажми на зелёный драгоценный камень", new Item[]{Items.EMERALD}),
                new Category("Нажми на голубой драгоценный камень", new Item[]{Items.DIAMOND}),
                new Category("Нажми на сочную зелёно-красную ягоду", new Item[]{Items.MELON_SLICE}),
                new Category("Нажми на оранжевый корнеплод", new Item[]{Items.CARROT})
        );
    }

    private GuiCaptcha() {}

    public static int categoryCount() {
        return CATEGORY_COUNT;
    }

    /** Pure layout picker: returns 27 category indices (target index appears once). */
    public static int[] pickLayoutIndices() {
        int catCount = CATEGORY_COUNT;
        int targetCatIdx = RNG.nextInt(catCount);
        List<Integer> otherIdx = new ArrayList<>();
        for (int i = 0; i < catCount; i++) {
            if (i != targetCatIdx) otherIdx.add(i);
        }
        Collections.shuffle(otherIdx, RNG);
        int targetSlot = RNG.nextInt(27);
        int[] out = new int[28]; // [0..26] = category idx per slot, [27] = targetSlot
        out[27] = targetSlot;
        int di = 0;
        for (int s = 0; s < 27; s++) {
            out[s] = (s == targetSlot) ? targetCatIdx : otherIdx.get(di++);
        }
        return out;
    }

    public static Challenge generate() {
        int[] layout = pickLayoutIndices();
        int targetSlot = layout[27];
        Category targetCat = ItemsHolder.CATEGORIES.get(layout[targetSlot]);
        Item targetItem = targetCat.items()[RNG.nextInt(targetCat.items().length)];
        List<Item> slots = new ArrayList<>(27);
        for (int s = 0; s < 27; s++) {
            if (s == targetSlot) {
                slots.add(targetItem);
            } else {
                Category c = ItemsHolder.CATEGORIES.get(layout[s]);
                slots.add(c.items()[RNG.nextInt(c.items().length)]);
            }
        }
        return new Challenge(targetCat.question(), targetItem, targetSlot, List.copyOf(slots));
    }

    public static void open(ServerPlayerEntity player, Challenge challenge, AuthManager am) {
        if (player == null) return;
        SimpleInventory inv = new SimpleInventory(27);
        for (int i = 0; i < 27; i++) {
            ItemStack st = new ItemStack(challenge.slots().get(i));
            st.set(DataComponentTypes.CUSTOM_NAME, Text.literal("•"));
            inv.setStack(i, st);
        }
        player.openHandledScreen(new SimpleNamedScreenHandlerFactory(
                (syncId, playerInv, p) -> new CaptchaScreenHandler(syncId,
                        new PlayerInventory(p, new EntityEquipment()), inv, am),
                Text.literal("Проверка: " + challenge.question())
        ));
    }

    public static final class CaptchaScreenHandler extends GenericContainerScreenHandler {
        private final AuthManager am;

        public CaptchaScreenHandler(int syncId, PlayerInventory playerInventory, Inventory inventory, AuthManager am) {
            super(ScreenHandlerType.GENERIC_9X3, syncId, playerInventory, inventory, 3);
            this.am = am;
        }

        @Override
        public void onSlotClick(int slotIndex, int button, SlotActionType actionType, PlayerEntity player) {
            if (!(player instanceof ServerPlayerEntity sp)) return;
            setCursorStack(ItemStack.EMPTY);
            if (slotIndex < 0 || slotIndex >= 27) {
                sendContentUpdates();
                return;
            }
            BotCaptcha.handleGuiClick(sp, slotIndex, am);
        }

        @Override
        public ItemStack quickMove(PlayerEntity player, int slot) {
            return ItemStack.EMPTY;
        }

        @Override
        public boolean canUse(PlayerEntity player) {
            return true;
        }
    }
}
