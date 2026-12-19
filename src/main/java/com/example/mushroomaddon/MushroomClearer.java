package com.example.mushroomaddon;

import meteordevelopment.meteorclient.events.render.Render3DEvent;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.renderer.ShapeMode;
import meteordevelopment.meteorclient.settings.BoolSetting;
import meteordevelopment.meteorclient.settings.DoubleSetting;
import meteordevelopment.meteorclient.settings.EnumSetting;
import meteordevelopment.meteorclient.settings.IntSetting;
import meteordevelopment.meteorclient.settings.Setting;
import meteordevelopment.meteorclient.settings.SettingGroup;
import meteordevelopment.meteorclient.systems.modules.Categories;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.meteorclient.utils.player.FindItemResult;
import meteordevelopment.meteorclient.utils.player.InvUtils;
import meteordevelopment.meteorclient.utils.render.color.Color;
import meteordevelopment.orbit.EventHandler;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.ItemTags;
import net.minecraft.tags.TagKey;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;

import static meteordevelopment.meteorclient.MeteorClient.mc;

/**
 * Select an area with Baritone (#sel pos1, #sel pos2), enable the module.
 * Every red / brown mushroom (and, optionally, huge mushroom blocks) inside is broken.
 * Baritone walks the player into reach; this module does the breaking.
 */
public class MushroomClearer extends Module {
    public enum PreferredTool { Axe, Hoe, Any }

    private final SettingGroup sgGeneral = settings.getDefaultGroup();

    private final Setting<Double> reach = sgGeneral.add(new DoubleSetting.Builder()
        .name("reach")
        .description("Max distance from your eyes to the block before breaking. Vanilla servers usually reject more than ~5.5.")
        .defaultValue(6.0).min(1.0).sliderMax(8.0)
        .build());

    private final Setting<PreferredTool> preferredTool = sgGeneral.add(new EnumSetting.Builder<PreferredTool>()
        .name("preferred-tool")
        .description("Tool used on huge mushroom blocks. Falls back to the other one, then to whatever you hold. Small mushrooms break instantly with anything.")
        .defaultValue(PreferredTool.Axe)
        .build());

    private final Setting<Boolean> hugeMushrooms = sgGeneral.add(new BoolSetting.Builder()
        .name("huge-mushrooms")
        .description("Also clear huge mushroom blocks (red/brown caps and stems).")
        .defaultValue(true)
        .build());

    private final Setting<Integer> timeout = sgGeneral.add(new IntSetting.Builder()
        .name("block-timeout")
        .description("Ticks to spend on one block before skipping it.")
        .defaultValue(80).min(10).sliderMax(200)
        .build());

    private final Setting<Boolean> render = sgGeneral.add(new BoolSetting.Builder()
        .name("render-target")
        .description("Highlight the block currently being worked on.")
        .defaultValue(true)
        .build());

    private final Set<BlockPos> remaining = new HashSet<>();
    private BlockPos target;
    private int cooldown;
    private int ticksOnTarget;
    private int pathRequests;
    private int cleared;
    private int skipped;
    private boolean usedBaritone;
    private boolean warnedNoTool;

    public MushroomClearer() {
        super(Categories.World, "mushroom-clearer",
            "Breaks every red and brown mushroom in your Baritone selection. Baritone walks, this breaks.");
    }

    private boolean isSmall(BlockState s) {
        return s.is(Blocks.RED_MUSHROOM) || s.is(Blocks.BROWN_MUSHROOM);
    }

    private boolean isHuge(BlockState s) {
        return s.is(Blocks.RED_MUSHROOM_BLOCK) || s.is(Blocks.BROWN_MUSHROOM_BLOCK) || s.is(Blocks.MUSHROOM_STEM);
    }

    private boolean isTarget(BlockState s) {
        return isSmall(s) || (hugeMushrooms.get() && isHuge(s));
    }

    @Override
    public void onActivate() {
        remaining.clear();
        target = null;
        cooldown = 0;
        ticksOnTarget = 0;
        pathRequests = 0;
        cleared = 0;
        skipped = 0;
        usedBaritone = false;
        warnedNoTool = false;

        if (mc.player == null || mc.level == null) {
            toggle();
            return;
        }

        if (!BaritoneBridge.isAvailable()) {
            error("Baritone is not installed. Put the Baritone jar for 26.1 in your mods folder.");
            toggle();
            return;
        }

        List<BlockPos[]> selections = BaritoneBridge.selections();
        if (selections.isEmpty()) {
            error("No Baritone selection. Use #sel pos1 and #sel pos2 (or #sel wand) first.");
            toggle();
            return;
        }

        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        for (BlockPos[] box : selections) {
            BlockPos min = box[0], max = box[1];
            for (int x = min.getX(); x <= max.getX(); x++) {
                for (int y = min.getY(); y <= max.getY(); y++) {
                    for (int z = min.getZ(); z <= max.getZ(); z++) {
                        cursor.set(x, y, z);
                        if (isTarget(mc.level.getBlockState(cursor))) remaining.add(cursor.immutable());
                    }
                }
            }
        }

        if (remaining.isEmpty()) {
            warning("No mushrooms found in the selection (unloaded chunks count as empty).");
            toggle();
            return;
        }

        info("Found %d mushroom blocks. Working...", remaining.size());
    }

    @Override
    public void onDeactivate() {
        if (usedBaritone && BaritoneBridge.isAvailable()) BaritoneBridge.cancel();
        remaining.clear();
        target = null;
    }

    @EventHandler
    private void onTick(TickEvent.Pre event) {
        if (mc.player == null || mc.level == null || mc.gameMode == null) return;
        if (cooldown > 0) {
            cooldown--;
            return;
        }

        if (target == null && !nextTarget()) {
            finish();
            return;
        }

        BlockState state = mc.level.getBlockState(target);
        if (!isTarget(state)) {
            completeTarget(); // broken (by us or anyone else)
            return;
        }

        if (ticksOnTarget++ >= timeout.get()) {
            skipTarget("took longer than " + timeout.get() + " ticks");
            return;
        }

        Vec3 center = Vec3.atCenterOf(target);
        Vec3 eye = mc.player.getEyePosition();
        if (eye.distanceTo(center) > reach.get()) {
            if (!BaritoneBridge.isBusy()) {
                if (pathRequests >= 3) {
                    skipTarget("Baritone could not get in reach");
                    return;
                }
                pathRequests++;
                usedBaritone = true;
                BaritoneBridge.goNear(target, Math.max(1, (int) (reach.get() - 3.0)));
                cooldown = 5;
            }
            ticksOnTarget = 0; // walking does not count against the timeout
            return;
        }

        // In reach: stop walking so we do not drift while breaking.
        if (BaritoneBridge.isBusy()) BaritoneBridge.cancel();

        if (isHuge(state)) equipTool();

        Direction face = Direction.getApproximateNearest(eye.x - center.x, eye.y - center.y, eye.z - center.z);
        mc.gameMode.continueDestroyBlock(target, face);
        mc.player.swing(InteractionHand.MAIN_HAND);
    }

    private void equipTool() {
        PreferredTool pref = preferredTool.get();
        if (pref == PreferredTool.Any) return;

        TagKey<Item> first = pref == PreferredTool.Axe ? ItemTags.AXES : ItemTags.HOES;
        TagKey<Item> second = pref == PreferredTool.Axe ? ItemTags.HOES : ItemTags.AXES;

        TagKey<Item> chosen = first;
        FindItemResult result = findTool(first);
        if (!result.found()) {
            chosen = second;
            result = findTool(second);
        }

        if (!result.found()) {
            if (!warnedNoTool) {
                warning("No usable axe or hoe in your hotbar - breaking huge mushrooms by hand is slow.");
                warnedNoTool = true;
            }
            return;
        }

        if (!usable(mc.player.getMainHandItem(), chosen)) InvUtils.swap(result.slot(), false);
    }

    private boolean nextTarget() {
        double best = Double.MAX_VALUE;
        BlockPos bestPos = null;
        Vec3 p = mc.player.position();

        for (Iterator<BlockPos> it = remaining.iterator(); it.hasNext(); ) {
            BlockPos pos = it.next();
            if (!isTarget(mc.level.getBlockState(pos))) {
                it.remove(); // already gone
                continue;
            }
            double d = pos.distToCenterSqr(p.x, p.y, p.z);
            if (d < best) {
                best = d;
                bestPos = pos;
            }
        }

        if (bestPos == null) return false;
        remaining.remove(bestPos);
        target = bestPos;
        ticksOnTarget = 0;
        pathRequests = 0;
        return true;
    }

    private void completeTarget() {
        cleared++;
        target = null;
    }

    private void skipTarget(String reason) {
        skipped++;
        if (skipped <= 5) warning("Skipping %s: %s", target.toShortString(), reason);
        target = null;
    }

    private void finish() {
        info("Done. %d cleared, %d skipped.", cleared, skipped);
        toggle();
    }

    private static boolean usable(ItemStack stack, TagKey<Item> tag) {
        if (!stack.is(tag)) return false;
        // Leave the last couple of uses so the tool does not break mid-job.
        return !stack.isDamageableItem() || stack.getMaxDamage() - stack.getDamageValue() > 2;
    }

    private static FindItemResult findTool(TagKey<Item> tag) {
        return InvUtils.findInHotbar(stack -> usable(stack, tag));
    }

    @EventHandler
    private void onRender3D(Render3DEvent event) {
        if (!render.get() || target == null) return;
        event.renderer.box(target, new Color(200, 60, 60, 60), new Color(200, 60, 60, 255), ShapeMode.Both, 0);
    }
}
