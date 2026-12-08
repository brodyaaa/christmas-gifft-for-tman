/*
 * ─────────────────────────────────────────────
 * Licensed under the MIT License.
 *
 * Disconnect is not affiliated with or endorsed by Mio.
 * Provided "as is", without warranty of any kind.
 * ─────────────────────────────────────────────
 */

package dev.disconnect.client.modules.movement;

import dev.disconnect.client.ClientAccess;
import dev.disconnect.client.ClientContext;
import dev.disconnect.client.events.EventHandler;
import dev.disconnect.client.events.EventStage;
import dev.disconnect.client.events.LivingEntityRotationEvent;
import dev.disconnect.client.events.LocalPlayerMoveEvent;
import dev.disconnect.client.events.LocalPlayerPreTickEvent;
import dev.disconnect.client.events.LocalPlayerSendPositionEvent;
import dev.disconnect.client.events.LocalPlayerTickEvent;
import dev.disconnect.client.events.MinecraftDisconnectEvent;
import dev.disconnect.client.events.PacketEvent;
import dev.disconnect.client.modules.Module;
import dev.disconnect.client.modules.ModuleCategory;
import dev.disconnect.client.settings.BooleanSetting;
import dev.disconnect.client.settings.EnumSetting;
import dev.disconnect.client.settings.NamedEntry;
import dev.disconnect.client.settings.NumberSetting;
import dev.disconnect.client.settings.Setting;
import dev.disconnect.client.utils.FlightRecBridge;
import dev.disconnect.client.utils.chat.ChatUtils;
import java.util.ArrayDeque;
import java.util.Locale;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.common.ServerboundPongPacket;
import net.minecraft.network.protocol.game.ClientboundPlayerPositionPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket;
import net.minecraft.network.protocol.game.ServerboundAcceptTeleportationPacket;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerCommandPacket;
import net.minecraft.network.protocol.game.ServerboundSetCarriedItemPacket;
import net.minecraft.network.protocol.game.ServerboundUseItemOnPacket;
import net.minecraft.network.protocol.game.ServerboundUseItemPacket;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.MoverType;
import net.minecraft.world.inventory.ClickType;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.enchantment.EnchantmentHelper;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

/**
 * Elytra flight pushed by a Riptide trident, with no water and no rockets.
 *
 * <p>How a push works. The anticheat keeps its own copy of the world and of our inventory, and both only change when
 * we answer its pings. So for the length of one push the answers are kept back, and in one batch we "use" a block and
 * a water bucket with the item swapped to the off hand first: the server sees an empty main hand and places nothing,
 * the anticheat still has the item in that hand and puts a block and water under us in its copy. One tick later the
 * trident is released. The anticheat finds us at the surface of its water and allows a Riptide launch; the server
 * launches nothing, so the launch is applied to our own motion here. Then the answers go out and the anticheat's
 * copy is corrected.
 *
 * <p>Between pushes it is plain elytra glide. Each tick a look direction is chosen for the glide physics (not the
 * camera) that keeps the height and the heading, and a push is taken whenever it gets closer to the wanted velocity
 * than waiting would. The water only counts in a narrow height band above a block layer, so the glide holds
 * {@code layer + 0.03} and a push is only planned inside that band.
 *
 * <p>Hotbar: a Riptide trident, a water bucket and a shield (or spyglass, or goat horn): that one is used right
 * before each release, and without it every push is set back. A full block (two or more) is needed over open air,
 * where there is no real block under us to put the water on. The off hand must be empty or hold a totem.
 *
 * <p>Keys: move keys steer, jump climbs, sneak descends. With Hover on, no key held means stand still in the air:
 * no movement is sent at all, apart from a short dip every two seconds for the server's own flying check.
 *
 * <p>Highway mode (HighwayFly): the heading is locked onto a highway axis (found from the obsidian / bedrock paving,
 * or the nearest of the eight axes), the height is kept inside the tunnel, AutoCenter steers back to the middle of
 * the corridor, back brakes, left / right nudge the heading.
 *
 * <p>Chest swap (ChestSwap, off by default): the chestplate stays on. The elytra sits in the hotbar and is clicked
 * onto the chest only for the instant of each glide start, then clicked off again. The server ends that glide a tick
 * later, the anticheat when we answer the ping in front of the "not gliding" flag - so the next start goes out on
 * the first move after that answer, never before it (a start while it still has us gliding is a violation that
 * never decays), and never while the answers are held for a push (its copy of our state is frozen then, and it
 * still has us gliding). Between starts it is the same plain glide as with the elytra worn. Without a server-side
 * glide the server's own speed check is the non-gliding one, so the speed is capped under 10 blocks a tick.
 *
 * <p>No launch from a dead stop: those are refused (see MIN_PUSH_SPEED). With next to no speed the glide first looks
 * level and lets a little height turn into speed.
 *
 * <p>Another module can fly this one through {@link #STEER} (heading, height, speed limit, no pushes) and, in chest
 * swap flight, ask for a drop: no more glide starts, and once the anticheat's glide has run out the fall is the
 * game's own, with nothing steered.
 */
public final class TridentFlyModule extends Module {
   private static final int CHEST_MENU_SLOT = 6;
   private static final int OFFHAND_SWAP_BUTTON = 40;
   private static final int MIN_PUSH_TICKS = 3;
   private static final long MIN_PUSH_MS = 465L;
   /** The fall per tick of the dip that resets the server's floating count, and the fall that counts as one. */
   private static final double DIP_VY = -0.06D;
   private static final double DIP_COUNTS = -0.0325D;
   /** A dip is due after this many ticks of level flight. */
   private static final double DUE_TICKS = 40.0D;
   private static final int NO_LIMIT = 720;
   private static final int MAX_HELD_PONGS = 256;
   private static final long HOLD_PONGS_MS = 1000L;
   private static final float[] PUSH_PITCHES = new float[]{0.0F, -1.0F, -2.0F, -3.0F, -5.0F, -10.0F, -15.0F, -20.0F, -30.0F};
   /** Launch pitches tried inside a highway tunnel: nearly level only. */
   private static final float[] HIGHWAY_PUSH_PITCHES = new float[]{0.0F, -1.0F, 1.0F, -2.0F, 2.0F, -3.0F};
   /** The sine table the launch direction is taken from on the other side. */
   private static final float[] OLD_TRIG = new float[65536];

   static {
      for (int i = 0; i < OLD_TRIG.length; i++) {
         OLD_TRIG[i] = (float) Math.sin(i * Math.PI * 2.0D / 65536.0D);
      }
   }

   private final Setting<Boolean> autoTakeoffSetting = this.add(new BooleanSetting("AutoTakeoff", true));
   /** Horizontal speed limit in blocks per second; the top of the slider means no limit. */
   private final Setting<Integer> maxSpeedSetting = this.add(new NumberSetting<>("MaxSpeed", 80, 1, NO_LIMIT).withUnit("b/s"));
   private final Setting<Boolean> hoverSetting = this.add(new BooleanSetting("Hover", true));
   /**
    * How fast jump climbs and sneak descends, in blocks per second (12 and 16 are the original's fixed 0.6 and 0.8 a
    * tick). A faster climb is paid for in forward speed: it is the glide turning speed into height.
    */
   private final Setting<Integer> climbSpeedSetting = this.add(new NumberSetting<>("ClimbSpeed", 12, 4, 40).withUnit("b/s"));
   private final Setting<Integer> descendSpeedSetting = this.add(new NumberSetting<>("DescendSpeed", 16, 4, 40).withUnit("b/s"));
   /**
    * Open-air pushes need a full block in the hotbar to pretend with. With none there, bring a stack up from the
    * inventory (into an empty hotbar slot, else over an item the hotbar holds twice). First flight 2026-12-08: the
    * hotbar had none, so all 30 pushes were over real ground and holding a direction in open air only sank.
    */
   private final Setting<Boolean> autoBlocksSetting = this.add(new BooleanSetting("AutoBlocks", true));
   /** Fly with the chestplate on: elytra in the hotbar, clicked on only around each glide start. Needs AutoTakeoff. */
   private final Setting<Boolean> chestSwapSetting = this.add(new BooleanSetting("ChestSwap", false));
   /** With no glide on the server, a move of 10 blocks or more is "moved too quickly" there. */
   private static final double SWAP_SPEED_CAP = 9.5D;
   /**
    * No launch below this horizontal speed (blocks a tick). Flights of 2026-12-08: 29 of 31 launches from under 0.32
    * blocks a second were set back, against 19 of 353 at speed with no setback in the three seconds before - and
    * every refused launch makes the next ones fail more often (47 of 209 within three seconds of a setback).
    * 0.34 to 0.37 blocks a second passed 7 of 7; the floor is 0.6. (At 1.0 a takeoff in a three-high tunnel fell through
    * the band too slow and landed again, twice in a row.)
    */
   private static final double MIN_PUSH_SPEED = 0.03D;

   /** What another module wants flown this tick. Valid for the tick it is stamped with (the player's tick count). */
   public static final class Steer {
      public int tick = Integer.MIN_VALUE;
      /** Heading, and whether to fly along it (false with no climb = hover). */
      public float yaw;
      public boolean go;
      /** Jump / sneak: 1 climbs, -1 descends. Ignored when a height is given. */
      public int climb;
      /** Height to fly to and hold (NaN: none). */
      public double height = Double.NaN;
      /** Horizontal speed limit in blocks a tick (NaN: the module's own). */
      public double speedCap = Double.NaN;
      /** No launches (each one changes the held item for a tick). */
      public boolean noPush;
      /** Chest swap flight only: no more glide starts; when the anticheat's glide has run out, plain falling. */
      public boolean drop;
   }

   public static final Steer STEER = new Steer();
   /** Highway mode: heading locked onto a highway axis, height kept inside the tunnel. */
   private final Setting<Boolean> highwayFlySetting = this.add(new BooleanSetting("HighwayFly", false));
   private final Setting<Highway> highwaySetting = this.add(new EnumSetting<>("Highway", Highway.AUTO, v -> this.highwayFlySetting.getValue()));
   private final Setting<Boolean> autoCenterSetting = this.add(new BooleanSetting("AutoCenter", true, v -> this.highwayFlySetting.getValue()));
   private final Setting<Integer> tunnelHeightSetting = this.add(new NumberSetting<>("TunnelHeight", 3, 2, 6, v -> this.highwayFlySetting.getValue()));

   private final ArrayDeque<Packet<?>> heldPongs = new ArrayDeque<>();
   /** Both guarded by heldPongs: a ping answer may be sent from the network thread. */
   private long holdPongsUntilMs;
   private boolean flushingPongs;
   /** The game thread is inside the loop that sends the kept answers. */
   private boolean drainingPongs;

   private final double[] gv = new double[3];
   private final double[] gv2 = new double[3];

   private double target;
   private double lastSentY = Double.NaN;
   private double pushStrength = 3.0D;
   private double tvx, tvy, tvz, pvx, pvy, pvz;
   private long lastPushMs, lastMoveSentMs, lastSureMs, groundNearSinceMs = -1L, windowStart;
   private int ticks, lastPushTick = -100, lastSetbackTick = -100, hoverDropTick = -100, recoverUntilTick = -100;
   private int airborneTicks, setbackStreak, sentDipRun, serverSlot, trackedServerSlot = -1, planCarpetY, climbing;
   private int lastBlockPullTick = -100;
   private boolean toldNoBlocks;
   /** Chest swap flight is on: the client keeps its glide flag whatever the server says. */
   private boolean virtualGlide;
   /** The anticheat has no glide for us: a start has to go out ahead of the next move. Game thread only. */
   private boolean grimGlideOff = true;
   /** A glide flag that arrived while the ping answers were held: it only counts once they are let go. */
   private Boolean pendingGlide;
   private int swapsSent, lastSwapTick = -100;
   /** A drop was asked for this tick; freeFall: the anticheat's glide is over as well, so this tick is the game's own fall. */
   private boolean dropping, freeFall;
   private boolean noPush, gathering;
   private double steerCap = Double.NaN;
   private float realYaw, lockedYaw, lockedPitch, plannedDirYaw, movementYaw, movementPitch;
   private float steeringYaw, steeringPitch, bestYaw, bestPitch;
   private float highwayYaw, activeSteerYaw;
   private double highwayOriginX, highwayOriginZ;
   private int highwayFloorY;
   private double corridorFloorTop, corridorRoofBottom, safeMinY, safeMaxY;
   private boolean highwayCorridorValid;
   /** The after-the-move step of this tick has run (it runs right behind the move packet, see postTick). */
   private boolean postTickRan;
   private boolean pushNext, burstAfterTick, restoreAfterTick, hovering, planDirect, horizKeys, plannedUp;
   private boolean sentFloating = true, dipStarted, teleportAnswer;
   /** This tick's glide ran with the steering look, so this tick's move has to carry it. */
   private boolean steerSend;
   /** This tick's glide is a hover: its move is thrown away. */
   private boolean hoverTravel;
   private volatile boolean setbackSeen;
   private Vec3 savedVelocity;
   private Hotbar items;

   public TridentFlyModule() {
      super("TridentFly", "Elytra flight pushed by a Riptide trident. Hotbar: Riptide trident, water bucket, full blocks.",
         ModuleCategory.MOVEMENT, new String[0]);
   }

   private static Minecraft mc() {
      return ClientAccess.disconnectMinecraft;
   }

   private static float oldSin(float v) {
      return OLD_TRIG[(int) (v * 10430.378F) & 65535];
   }

   private static float oldCos(float v) {
      return OLD_TRIG[(int) (v * 10430.378F + 16384.0F) & 65535];
   }

   private static void note(String text) {
      FlightRecBridge.note(() -> "tridentfly " + text);
   }

   @Override
   public String getInfo() {
      LocalPlayer player = mc().player;
      if (player == null) {
         return null;
      }
      String need = this.missing(player);
      if (need != null) {
         return need;
      }
      if (this.swapWanted(player) && this.elytraHotbarSlot(player) < 0) {
         return "chest swap: elytra in hotbar";
      }
      if (this.freeFall) {
         return "swap drop";
      }
      if (!player.isFallFlying()) {
         return this.autoTakeoffSetting.getValue() ? "taking off" : "not gliding";
      }
      if (mc().level != null && player.getY() > this.pushCeiling() + 0.5D) {
         return "too high: no pushes over the build limit";
      }
      String prefix = (this.virtualGlide ? "swap " : "") + (this.highwayFlySetting.getValue() ? "hw " : "");
      return this.hovering ? prefix + "hover"
         : this.gathering ? prefix + "gathering speed"
         : prefix + String.format(Locale.ROOT, "%.0f b/s", player.getDeltaMovement().horizontalDistance() * 20.0D);
   }

   // ───────────────────────────────────────────── on / off

   @Override
   public void onEnable() {
      LocalPlayer player = mc().player;
      this.ticks = this.airborneTicks = this.setbackStreak = 0;
      this.lastPushTick = this.lastSetbackTick = this.hoverDropTick = this.recoverUntilTick = -100;
      this.lastPushMs = 0L;
      this.pushNext = this.burstAfterTick = this.restoreAfterTick = this.hovering = this.setbackSeen = false;
      this.steerSend = this.hoverTravel = this.teleportAnswer = this.highwayCorridorValid = false;
      this.items = null;
      this.savedVelocity = null;
      this.lastBlockPullTick = -100;
      this.toldNoBlocks = false;
      this.virtualGlide = false;
      this.grimGlideOff = player == null || !player.isFallFlying();
      this.pendingGlide = null;
      this.swapsSent = 0;
      this.lastSwapTick = -100;
      this.dropping = this.freeFall = this.noPush = this.gathering = false;
      this.steerCap = Double.NaN;
      this.target = player == null ? 0.0D : Math.round(player.getY()) + 0.03D;
      if (player != null) {
         this.serverSlot = player.getInventory().getSelectedSlot();
         this.trackedServerSlot = this.serverSlot;
         this.movementYaw = player.getYRot();
         this.movementPitch = player.getXRot();
         this.activeSteerYaw = this.movementYaw;
         if (mc().level != null) {
            this.initHighwayState(player);
            if (this.highwayFlySetting.getValue()) {
               this.target = this.computeHighwayTargetY(player);
            }
         }
      } else {
         this.trackedServerSlot = -1;
      }
      this.resetFloatTracker();
   }

   @Override
   public void onDisable() {
      LocalPlayer player = mc().player;
      if (player != null) {
         if (this.restoreAfterTick || this.pushNext) {
            this.holdSlot(player.getInventory().getSelectedSlot());
         }
         if (this.hovering && this.savedVelocity != null) {
            player.setDeltaMovement(this.savedVelocity);
         }
         this.endVirtualGlide(player, "module off");
      }
      this.pushNext = this.burstAfterTick = this.restoreAfterTick = this.hovering = false;
      this.steerSend = this.hoverTravel = this.highwayCorridorValid = false;
      this.dropping = this.freeFall = this.noPush = this.gathering = false;
      this.releasePongs();
   }

   @EventHandler
   private void onLeft(MinecraftDisconnectEvent event) {
      this.hoverDropTick = -100;
      this.trackedServerSlot = -1;
      this.hovering = this.steerSend = this.hoverTravel = this.pushNext = this.burstAfterTick = this.restoreAfterTick = false;
      this.highwayCorridorValid = false;
      this.virtualGlide = false;
      this.grimGlideOff = true;
      this.pendingGlide = null;
      this.dropping = this.freeFall = false;
      this.releasePongs();
   }

   // ───────────────────────────────────────────── the tick, before the game's own

   @EventHandler
   private void onPreTick(LocalPlayerPreTickEvent event) {
      LocalPlayer player = mc().player;
      this.steerSend = this.hoverTravel = this.postTickRan = false;
      if (!this.isToggled() || player == null || mc().level == null || mc().getConnection() == null) {
         return;
      }
      this.ticks++;
      Steer ext = STEER.tick == player.tickCount ? STEER : null;
      this.steerCap = ext != null ? ext.speedCap : Double.NaN;
      this.noPush = ext != null && ext.noPush;
      this.gathering = false;
      boolean drop = ext != null && ext.drop && this.virtualGlide;
      if (drop != this.dropping) {
         this.dropping = drop;
         final int sinceStart = this.ticks - this.lastSwapTick;
         note(drop ? "drop: no more glide starts, last one " + sinceStart + " ticks ago" : "drop over");
      }
      // the anticheat's glide ends when we answer the ping in front of the server's "not gliding": from the first move
      // after that, with no new start, it is plain falling for it - and so it has to be for us
      boolean holdingAnswers = this.holdingNow();
      if (drop && !holdingAnswers && this.pendingGlide != null) {
         // a flag that came in while answers were held counts from the moment they are out
         this.grimGlideOff = !this.pendingGlide;
         this.pendingGlide = null;
      }
      this.freeFall = drop && this.grimGlideOff && !holdingAnswers;
      // chest swap flight: decided first, so that the recovery glide after setbacks keeps the client gliding too
      if (this.virtualGlide) {
         // the worn item is not asked: the server's inventory updates from between the two clicks of a swap show the
         // elytra on the chest for a moment, and an elytra that really stayed on just means a real glide
         String over = !this.chestSwapSetting.getValue() ? "setting off"
            : player.onGround() ? "landed"
            : player.isInWater() || player.isInLava() ? "in a fluid"
            : this.elytraHotbarSlot(player) < 0 && !player.getItemBySlot(EquipmentSlot.CHEST).is(Items.ELYTRA) ? "no elytra" : null;
         if (over != null) {
            this.endVirtualGlide(player, over);
            this.freeFall = false;
         } else if (this.freeFall) {
            if (player.isFallFlying()) {
               player.stopFallFlying();
            }
         } else if (!player.isFallFlying()) {
            // the server's "not gliding" flag reached the client: our glide goes on, the next start is on its way
            player.startFallFlying();
         }
      }

      if (!this.sentFloating && System.currentTimeMillis() - this.lastMoveSentMs >= 100L) {
         this.markSure(this.lastMoveSentMs);
         this.dipStarted = false;
      }

      if (this.setbackSeen) {
         this.setbackSeen = false;
         this.setbackStreak = this.ticks - this.lastSetbackTick <= 60 ? this.setbackStreak + 1 : 1;
         this.lastSetbackTick = this.ticks;
         this.sentFloating = true;
         this.dipStarted = false;
         this.sentDipRun = 0;
         if (this.hovering) {
            this.savedVelocity = player.getDeltaMovement();
         }
         if (this.pushNext) {
            this.pushNext = false;
            this.restoreAfterTick = true;
            this.movementYaw = player.getYRot();
            this.movementPitch = player.getXRot();
         }
         if (this.setbackStreak >= 3 && this.recoverUntilTick < this.ticks) {
            this.recoverUntilTick = this.ticks + 40;
         }
         final int streak = this.setbackStreak;
         note(String.format(Locale.ROOT, "setback, %d in a row", streak));
      }

      if (!this.pushNext && !this.burstAfterTick && !this.restoreAfterTick) {
         this.serverSlot = this.currentServerSlot() >= 0 ? this.currentServerSlot() : player.getInventory().getSelectedSlot();
      }
      if (this.ticks < this.recoverUntilTick) {
         // three setbacks in a row: two seconds of plain glide with everything let go
         this.pushNext = this.burstAfterTick = false;
         this.holdSlot(player.getInventory().getSelectedSlot());
         this.releasePongs();
         return;
      }

      if (this.freeFall) {
         // the game's own fall: nothing is steered and nothing is set up
         if (this.pushNext) {
            this.restoreAfterTick = true;
         }
         this.pushNext = this.hovering = false;
         this.climbing = 0;
         this.movementYaw = player.getYRot();
         this.movementPitch = player.getXRot();
         return;
      }

      if (!player.isFallFlying()) {
         if (this.pushNext) {
            this.restoreAfterTick = true;
         }
         this.pushNext = this.hovering = false;
         this.movementYaw = player.getYRot();
         this.movementPitch = player.getXRot();
         this.target = Math.round(player.getY()) + 0.03D;
         if (this.autoTakeoffSetting.getValue()) {
            this.attemptTakeoff(player);
         }
         return;
      }

      if (this.autoBlocksSetting.getValue() && !this.pushNext && !this.burstAfterTick && !this.restoreAfterTick) {
         this.ensureBlocks(player);
      }

      if (drop) {
         // the glide ticks the anticheat still has for us: looking straight down along the heading, no launch
         if (this.pushNext) {
            this.pushNext = false;
            this.restoreAfterTick = true;
         }
         this.hovering = false;
         this.climbing = 0;
         this.movementYaw = ext.yaw + (this.ticks % 2 == 0 ? 0.001F : -0.001F);
         this.movementPitch = 90.0F;
         return;
      }

      double y = player.getY();
      double vy = player.getDeltaMovement().y;
      boolean up = ext != null ? ext.climb > 0 : mc().options.keyJump.isDown();
      boolean down = ext != null ? ext.climb < 0 : mc().options.keyShift.isDown();
      boolean toHeight = ext != null && !Double.isNaN(ext.height);
      if (toHeight) {
         up = ext.height - y > 2.5D;
         down = ext.height - y < -2.5D;
      }
      int climb = up != down ? (up ? 1 : -1) : 0;
      double ceiling = this.pushCeiling();
      if (climb > 0 && y >= ceiling - 0.5D) {
         climb = 0;
      }
      boolean hwMode = this.highwayFlySetting.getValue() && ext == null;
      if (hwMode) {
         this.updateHighwayCorridor(player);
         this.target = climb != 0 ? Mth.clamp(y, this.safeMinY, this.safeMaxY) : this.computeHighwayTargetY(player);
      } else {
         this.highwayCorridorValid = false;
         if (climb != 0) {
            this.target = y;
         } else if (this.climbing != 0) {
            // the key was let go: level out at the next block layer the current motion reaches
            this.target = vy > 0.0D ? Math.ceil(y + vy * vy / 0.12D - 0.03D) + 0.03D
               : (vy < -0.1D ? Math.floor(y + 1.5D * vy + 0.03D) + 0.03D : Math.floor(y + 0.5D) + 0.03D);
         }
      }

      if (toHeight && climb == 0) {
         this.target = Math.round(ext.height) + 0.03D;
      }
      if (this.target > ceiling) {
         this.target = ceiling;
      }
      this.climbing = climb;
      this.realYaw = player.getYRot();
      int side = (mc().options.keyRight.isDown() ? 1 : 0) - (mc().options.keyLeft.isDown() ? 1 : 0);
      int fwd = (mc().options.keyUp.isDown() ? 1 : 0) - (mc().options.keyDown.isDown() ? 1 : 0);
      boolean steer = this.hoverSetting.getValue();
      boolean keys;
      float steerYaw;
      boolean wasHovering = this.hovering;
      if (hwMode) {
         // on a highway: always forward along the axis; back brakes, a block ahead stops, left / right nudge
         boolean blocked = this.isHighwayBlockedAhead(player);
         boolean braking = mc().options.keyDown.isDown();
         keys = !braking && !blocked;
         this.horizKeys = keys;
         this.hovering = steer && !keys && climb == 0;
         steerYaw = this.highwayYaw + this.computeHighwayYawCorrection(player) + side * 8.0F;
      } else {
         keys = side != 0 || fwd != 0;
         this.horizKeys = keys;
         float offset = steer ? (float) Math.toDegrees(Math.atan2(side, fwd)) : 0.0F;
         steerYaw = this.realYaw + offset;
         this.hovering = steer && !keys && climb == 0;
         if (ext != null) {
            keys = ext.go;
            this.horizKeys = keys;
            steerYaw = ext.yaw;
            this.hovering = !keys && climb == 0;
         }
      }
      if (this.hovering && wasHovering && !this.pushNext && !this.burstAfterTick && this.antiFloatDue()) {
         // one tick out of the hover for the dip
         this.hovering = false;
         this.hoverDropTick = this.ticks;
      }

      if (this.hovering) {
         this.movementYaw = this.realYaw;
         this.movementPitch = player.getXRot();
         if (!wasHovering) {
            this.savedVelocity = player.getDeltaMovement();
         }
         if (this.pushNext) {
            this.pushNext = false;
            this.restoreAfterTick = true;
         }
      } else {
         this.activeSteerYaw = steerYaw;
         this.smartTick(player, y, steerYaw);
      }
   }

   private void attemptTakeoff(LocalPlayer player) {
      if (this.swapWanted(player)) {
         // chest swap: nothing is equipped; two ticks off the ground the glide is ours, and the first start goes out
         // with that tick's move (see chestSwap)
         if (this.elytraHotbarSlot(player) < 0) {
            return;
         }
         if (player.onGround()) {
            this.airborneTicks = 0;
            player.jumpFromGround();
         } else if (!player.isInWater() && !player.isInLava() && ++this.airborneTicks >= 2
               && (player.getDeltaMovement().y <= 0.0D || mc().level.noCollision(player, player.getBoundingBox().move(0.0D, 1.0D, 0.0D)))) {
            // under a low roof the glide waits for the top of the jump: the server has us standing, 1.8 tall, and a
            // glide that rises past where a standing player fits is put back (10 times in one tunnel, 2026-12-08)
            this.virtualGlide = true;
            this.grimGlideOff = true;
            this.pendingGlide = null;
            player.startFallFlying();
            this.target = this.highwayFlySetting.getValue() ? this.computeHighwayTargetY(player) : player.getY() + 30.0D;
            note("chest swap flight on");
         }
         return;
      }
      if (!this.ensureElytraEquipped(player)) {
         return;
      }
      if (player.onGround()) {
         this.airborneTicks = 0;
         player.jumpFromGround();
      } else if (!player.isInWater() && !player.isInLava() && ++this.airborneTicks >= 2 && player.tryToStartFallFlying()) {
         mc().getConnection().send(new ServerboundPlayerCommandPacket(player, ServerboundPlayerCommandPacket.Action.START_FALL_FLYING));
         this.target = this.highwayFlySetting.getValue() ? this.computeHighwayTargetY(player) : player.getY() + 30.0D;
      }
   }

   private void say(String text) {
      if (mc().player != null) {
         ChatUtils.printChat(Component.literal("TridentFly: " + text), ChatUtils.moduleSignature(this), ChatUtils.MessagePriority.MID);
      }
   }

   private static boolean pushItem(ItemStack stack) {
      return stack.is(Items.TRIDENT) || stack.is(Items.WATER_BUCKET) || stack.is(Items.SHIELD) || stack.is(Items.SPYGLASS)
         || stack.is(Items.GOAT_HORN);
   }

   /**
    * No full block in the hotbar: once a second, look for a stack in the inventory and swap it into the hotbar - an
    * empty slot first, else a slot whose item the hotbar holds a second time. Never over the trident, the bucket or
    * the shield. Says once what it did, or that there is nothing to bring up.
    */
   private void ensureBlocks(LocalPlayer player) {
      if (this.ticks - this.lastBlockPullTick < 20 || mc().gameMode == null || player.containerMenu != player.inventoryMenu) {
         return;
      }
      for (int i = 0; i < 9; i++) {
         if (this.fakeBlockItem(player.getInventory().getItem(i))) {
            return;
         }
      }
      this.lastBlockPullTick = this.ticks;
      int from = -1;
      int most = 0;
      for (int i = 9; i < 36; i++) {
         ItemStack stack = player.getInventory().getItem(i);
         if (this.fakeBlockItem(stack) && stack.getCount() > most) {
            most = stack.getCount();
            from = i;
         }
      }
      if (from < 0) {
         if (!this.toldNoBlocks) {
            this.toldNoBlocks = true;
            this.say("no full blocks in your inventory. Pushes in open air need a stack (obsidian, netherrack, cobblestone) in the hotbar; without one it only pushes 2 blocks over real ground.");
            note("no full blocks in hotbar or inventory");
         }
         return;
      }
      int to = -1;
      for (int i = 0; i < 9 && to < 0; i++) {
         if (player.getInventory().getItem(i).isEmpty()) {
            to = i;
         }
      }
      for (int i = 8; i >= 0 && to < 0; i--) {
         ItemStack stack = player.getInventory().getItem(i);
         if (pushItem(stack)) {
            continue;
         }
         for (int j = 0; j < 9; j++) {
            if (j != i && ItemStack.isSameItem(stack, player.getInventory().getItem(j))) {
               to = i;
               break;
            }
         }
      }
      if (to < 0) {
         if (!this.toldNoBlocks) {
            this.toldNoBlocks = true;
            this.say("hotbar is full: put a stack of full blocks in it for pushes in open air.");
            note("blocks in inventory but no hotbar slot to put them in");
         }
         return;
      }
      String name = player.getInventory().getItem(from).getHoverName().getString();
      mc().gameMode.handleInventoryMouseClick(player.inventoryMenu.containerId, from, to, ClickType.SWAP, player);
      final int slot = to + 1;
      this.say(name + " moved to hotbar slot " + slot + " for pushes in open air.");
      note("blocks moved to hotbar slot " + slot);
   }

   /** Chest swap applies: the setting is on and it is not an elytra that is worn. */
   private boolean swapWanted(LocalPlayer player) {
      return this.chestSwapSetting.getValue() && !player.getItemBySlot(EquipmentSlot.CHEST).is(Items.ELYTRA);
   }

   private int elytraHotbarSlot(LocalPlayer player) {
      for (int i = 0; i < 9; i++) {
         if (player.getInventory().getItem(i).is(Items.ELYTRA)) {
            return i;
         }
      }
      return -1;
   }

   private void endVirtualGlide(LocalPlayer player, String why) {
      if (!this.virtualGlide) {
         return;
      }
      this.virtualGlide = false;
      this.grimGlideOff = true;
      this.pendingGlide = null;
      if (!player.getItemBySlot(EquipmentSlot.CHEST).is(Items.ELYTRA)) {
         player.stopFallFlying();
      }
      final int swaps = this.swapsSent;
      note("chest swap flight over: " + why + ", " + swaps + " swaps");
   }

   private boolean holdingNow() {
      synchronized (this.heldPongs) {
         return this.holdPongsUntilMs != 0L || this.flushingPongs || !this.heldPongs.isEmpty();
      }
   }

   /**
    * One glide start with the chestplate on: click the elytra from its hotbar slot onto the chest, START, click it
    * back. Sent ahead of this tick's move, and only when the anticheat has ended the glide of the last one.
    */
   private void chestSwap(LocalPlayer player) {
      int slot = this.elytraHotbarSlot(player);
      if (slot < 0 || mc().gameMode == null || player.containerMenu != player.inventoryMenu || mc().getConnection() == null) {
         return;
      }
      int container = player.inventoryMenu.containerId;
      mc().gameMode.handleInventoryMouseClick(container, CHEST_MENU_SLOT, slot, ClickType.SWAP, player);
      mc().getConnection().send(new ServerboundPlayerCommandPacket(player, ServerboundPlayerCommandPacket.Action.START_FALL_FLYING));
      player.startFallFlying();
      mc().gameMode.handleInventoryMouseClick(container, CHEST_MENU_SLOT, slot, ClickType.SWAP, player);
      this.grimGlideOff = false;
      this.swapsSent++;
      this.lastSwapTick = this.ticks;
   }

   // ───────────────────────────────────────────── for a module that flies this one

   /** Chest swap flight is on (the only flight a drop can be asked in). */
   public boolean swapFlight() {
      return this.isToggled() && this.virtualGlide;
   }

   /** This tick is the game's own fall (a drop, and the anticheat's glide has run out). */
   public boolean freeFalling() {
      return this.freeFall;
   }

   /** Ticks since the last glide start went out. */
   public int ticksSinceStart() {
      return this.ticks - this.lastSwapTick;
   }

   /** Glide ticks the anticheat still has for us if no more start goes out (starts run three ticks apart). */
   public int glideTicksLeft() {
      return this.grimGlideOff ? 0 : Math.max(1, 3 - (this.ticks - this.lastSwapTick));
   }

   public int ticksSincePush() {
      return this.ticks - this.lastPushTick;
   }

   /** One tick of elytra physics with this look. */
   public static Vec3 glideTick(Vec3 velocity, float yaw, float pitch) {
      return glideStep(velocity, yaw, pitch);
   }

   private boolean ensureElytraEquipped(LocalPlayer player) {
      if (player.getItemBySlot(EquipmentSlot.CHEST).is(Items.ELYTRA)) {
         return true;
      }
      if (mc().gameMode == null || player.containerMenu != player.inventoryMenu) {
         return false;
      }

      int foundSlot = -1;
      boolean inOffhand = player.getOffhandItem().is(Items.ELYTRA);
      if (!inOffhand) {
         for (int i = 0; i < 36; i++) {
            if (player.getInventory().getItem(i).is(Items.ELYTRA)) {
               foundSlot = i;
               break;
            }
         }
         if (foundSlot < 0) {
            return false;
         }
      }

      int containerId = player.containerMenu.containerId;
      if (inOffhand) {
         mc().gameMode.handleInventoryMouseClick(containerId, CHEST_MENU_SLOT, OFFHAND_SWAP_BUTTON, ClickType.SWAP, player);
      } else if (foundSlot < 9) {
         mc().gameMode.handleInventoryMouseClick(containerId, CHEST_MENU_SLOT, foundSlot, ClickType.SWAP, player);
      } else {
         mc().gameMode.handleInventoryMouseClick(containerId, foundSlot, 0, ClickType.PICKUP, player);
         mc().gameMode.handleInventoryMouseClick(containerId, CHEST_MENU_SLOT, 0, ClickType.PICKUP, player);
         mc().gameMode.handleInventoryMouseClick(containerId, foundSlot, 0, ClickType.PICKUP, player);
      }
      return player.getItemBySlot(EquipmentSlot.CHEST).is(Items.ELYTRA);
   }

   // ───────────────────────────────────────────── the glide itself

   /**
    * The glide physics of this tick run with the steering look, not the camera's (the hook puts the camera back
    * afterwards). In a hover the motion is zeroed here and the move itself is thrown away below.
    */
   @EventHandler(priority = -20000)
   private void onTravel(LivingEntityRotationEvent event) {
      LocalPlayer player = mc().player;
      if (!this.isToggled() || event.isJump() || player == null || !player.isFallFlying() || player.isInWater() || player.isInLava()) {
         return;
      }
      if (this.hovering) {
         player.setDeltaMovement(Vec3.ZERO);
         player.resetFallDistance();
         this.hoverTravel = true;
         return;
      }
      this.steeringYaw = this.movementYaw;
      this.steeringPitch = this.movementPitch;
      event.setYaw(this.steeringYaw);
      event.setPitch(this.steeringPitch);
      event.cancel();
      this.steerSend = true;
   }

   @EventHandler(priority = -20000)
   private void onMove(LocalPlayerMoveEvent event) {
      if (this.hoverTravel && event.getMoverType() == MoverType.SELF) {
         this.hoverTravel = false;
         event.cancel();
      }
   }

   /** The move of a steered tick carries the look its glide was run with. */
   @EventHandler(priority = -20000)
   private void onSendPosition(LocalPlayerSendPositionEvent event) {
      if (event.getStage() == EventStage.Post) {
         this.postTick();
         return;
      }
      if (event.getStage() != EventStage.Pre) {
         return;
      }
      LocalPlayer player = mc().player;
      if (this.virtualGlide && this.isToggled() && player != null) {
         boolean holding = this.holdingNow();
         if (!holding && this.pendingGlide != null) {
            this.grimGlideOff = !this.pendingGlide;
            this.pendingGlide = null;
         }
         // not while the answers are held (it still has us gliding, and a start now would be one too many), and not in
         // a hover, where no move goes out at all
         if (this.grimGlideOff && !holding && !this.dropping && !(this.hovering && !this.burstAfterTick)) {
            this.chestSwap(player);
         }
      }
      if (!this.steerSend) {
         return;
      }
      this.steerSend = false;
      event.setYaw(this.steeringYaw);
      event.setPitch(this.steeringPitch);
   }

   // ───────────────────────────────────────────── packets

   @EventHandler
   private void onReceive(PacketEvent.Receive event) {
      if (event.getPacket() instanceof ClientboundPlayerPositionPacket) {
         this.setbackSeen = true;
      } else if (this.virtualGlide && event.getPacket() instanceof ClientboundSetEntityDataPacket data) {
         LocalPlayer player = mc().player;
         if (player != null && data.id() == player.getId()) {
            for (var value : data.packedItems()) {
               if (value.id() == 0 && value.value() instanceof Byte flags) {
                  // on the game thread, behind the answer to the ping the anticheat sent in front of this packet: it
                  // changes its own glide state when that answer arrives, so while answers are held nothing has changed
                  final boolean gliding = (flags & 0x80) != 0;
                  mc().execute(() -> {
                     if (this.holdingNow()) {
                        this.pendingGlide = gliding;
                     } else {
                        this.pendingGlide = null;
                        this.grimGlideOff = !gliding;
                     }
                  });
               }
            }
         }
      }
   }

   /** Ahead of everyone who counts a ping answer as sent. */
   @EventHandler(priority = 18000)
   private void onPongSend(PacketEvent.Send event) {
      if (event.isCancelled() || !(event.getPacket() instanceof ServerboundPongPacket)) {
         return;
      }
      boolean gameThread = mc().isSameThread();
      synchronized (this.heldPongs) {
         if (this.flushingPongs) {
            if (gameThread && this.drainingPongs) {
               return; // one of the kept answers on its way out
            }
            // a new one while the kept ones are waiting to go out: behind them, never ahead
            this.heldPongs.addLast(event.getPacket());
            event.cancel();
            return;
         }
         if (this.holdPongsUntilMs == 0L) {
            return;
         }
         boolean over = System.currentTimeMillis() >= this.holdPongsUntilMs || this.heldPongs.size() >= MAX_HELD_PONGS;
         if (!over || !gameThread) {
            this.heldPongs.addLast(event.getPacket());
            event.cancel();
            if (!over) {
               return;
            }
         }
      }
      // the hold ran out (or filled up): everything kept goes out, and on the game thread this one follows them
      this.releasePongs();
   }

   /** After everyone else: what is still uncancelled here is what goes out. */
   @EventHandler(priority = -20000)
   private void onSend(PacketEvent.Send event) {
      LocalPlayer player = mc().player;
      if (!this.isToggled() || player == null || event.isCancelled() || !mc().isSameThread()) {
         return;
      }
      Packet<?> packet = event.getPacket();
      boolean answer = false;
      if (packet instanceof ServerboundAcceptTeleportationPacket) {
         this.releasePongs();
         this.teleportAnswer = true;
      } else if (this.teleportAnswer && packet instanceof ServerboundMovePlayerPacket move && move.hasPosition()) {
         // the position that answers a teleport: passes untouched and is not a sample for the floating count
         this.teleportAnswer = false;
         answer = true;
      } else if (this.hovering && !this.burstAfterTick && packet instanceof ServerboundMovePlayerPacket) {
         event.cancel();
         return;
      } else if (packet instanceof ServerboundUseItemPacket || packet instanceof ServerboundUseItemOnPacket) {
         long now = System.currentTimeMillis();
         if (now - this.windowStart >= 300L) {
            this.windowStart = now;
         }
      }

      if (packet instanceof ServerboundSetCarriedItemPacket carry) {
         this.trackedServerSlot = carry.getSlot();
      } else if (packet instanceof ServerboundMovePlayerPacket move) {
         if (answer) {
            if (move.hasPosition()) {
               this.lastSentY = move.getY(this.lastSentY);
            }
         } else {
            this.trackSentMove(player, move);
         }
      }
   }

   /** Every kept answer goes out, in order. One is never dropped: an unanswered ping is a kick. */
   private void releasePongs() {
      synchronized (this.heldPongs) {
         this.holdPongsUntilMs = 0L;
         if (this.flushingPongs || this.heldPongs.isEmpty()) {
            return;
         }
         this.flushingPongs = true;
      }
      Runnable flush = () -> {
         boolean done = false;
         try {
            ClientPacketListener connection = mc().getConnection();
            while (true) {
               Packet<?> pong;
               synchronized (this.heldPongs) {
                  pong = this.heldPongs.pollFirst();
                  this.drainingPongs = pong != null;
                  if (pong == null) {
                     this.flushingPongs = false;
                     done = true;
                     return;
                  }
               }
               if (connection != null && connection.getConnection().isConnected()) {
                  connection.send(pong);
               }
            }
         } finally {
            if (!done) {
               synchronized (this.heldPongs) {
                  this.flushingPongs = false;
                  this.drainingPongs = false;
               }
            }
         }
      };
      if (mc().isSameThread()) {
         flush.run();
      } else {
         mc().execute(flush);
      }
   }

   private int currentServerSlot() {
      return this.trackedServerSlot >= 0 ? this.trackedServerSlot : this.serverSlot;
   }

   private void holdSlot(int slot) {
      if (mc().getConnection() != null && slot >= 0 && slot != this.currentServerSlot()) {
         mc().getConnection().send(new ServerboundSetCarriedItemPacket(slot));
         this.serverSlot = slot;
         this.trackedServerSlot = slot;
      }
   }

   // ───────────────────────────────────────────── the tick, after the game's own

   /** A tick whose move step never ran (riding something): the after-the-move step still has to happen. */
   @EventHandler
   private void onPostTick(LocalPlayerTickEvent event) {
      this.postTick();
   }

   /**
    * Runs right behind this tick's move packet (the end of the send-position step), so that the set-up of a push is
    * the very next thing on the wire after the move it belongs to, ahead of whatever else the rest of the tick sends.
    */
   private void postTick() {
      LocalPlayer player = mc().player;
      if (this.postTickRan || !this.isToggled() || player == null) {
         return;
      }
      this.postTickRan = true;
      this.hoverTravel = false;
      if (this.hovering && this.savedVelocity != null) {
         player.setDeltaMovement(this.savedVelocity);
      }
      if (this.restoreAfterTick) {
         this.restoreAfterTick = false;
         this.holdSlot(player.getInventory().getSelectedSlot());
         this.releasePongs();
      }
      if (!this.burstAfterTick) {
         return;
      }
      this.burstAfterTick = false;
      if (this.setbackSeen) {
         return;
      }

      this.tvx = this.pvx;
      this.tvy = this.pvy;
      this.tvz = this.pvz;
      Vec3 v = player.getDeltaMovement();
      this.pushStrength = this.riptideBoost(player) / 20.0D;
      this.bestPush(v.x, v.y, v.z, this.plannedUp, player.getY(), this.activeSteerYaw);
      this.lockedYaw = this.plannedDirYaw + Mth.wrapDegrees(this.bestYaw - this.plannedDirYaw);
      this.lockedPitch = this.bestPitch;
      double after = glideStep(v.add(pushVector(this.lockedYaw, this.lockedPitch, this.pushStrength)), this.lockedYaw, this.lockedPitch)
         .horizontalDistance();
      if (this.underCap(after) && this.planColumn(player, player.getY()) && this.levelLookClear(player) && this.paperWindowOk(0L)) {
         this.sendBurst(player);
         this.pushNext = true;
      }
   }

   // ───────────────────────────────────────────── choosing the look, and when to push

   private void smartTick(LocalPlayer player, double y, float steerYaw) {
      Vec3 m = player.getDeltaMovement();
      this.pushStrength = this.riptideBoost(player) / 20.0D;
      double s = m.horizontalDistance() + (this.horizKeys ? this.pushStrength : 0.0D);
      double rad = Math.toRadians(steerYaw);
      this.tvx = -Math.sin(rad) * s;
      this.tvz = Math.cos(rad) * s;
      this.tvy = this.vyStar(y);
      if (this.pushNext) {
         this.pushNext = false;
         this.push(player, this.lockedYaw, this.lockedPitch);
         this.restoreAfterTick = true;
         this.movementYaw = this.lockedYaw;
         this.movementPitch = this.lockedPitch;
         return;
      }

      float yaw = steerYaw;
      // the set-up tick looks straight down and keeps 99% of the speed
      boolean slow = m.horizontalDistance() * 0.99D < MIN_PUSH_SPEED;
      if (slow && (this.horizKeys || this.climbing > 0)) {
         // next to no speed: a level look turns falling into speed at no cost in lift (about half a block for the
         // first block a second), and keeps the most height while a takeoff jump is still rising
         this.gathering = true;
         this.movementYaw = yaw + (this.ticks % 2 == 0 ? 0.001F : -0.001F);
         this.movementPitch = 0.0F;
         return;
      }
      float pitch = this.pitchFor(m.x, m.y, m.z, yaw, this.tvy);
      if (!slow && !this.noPush && this.pushReady(player, 50L)) {
         boolean up = this.pushPathClear(player, m, yaw, -15.0F);
         // a push tick starts with one glide step looking straight down, which is where the bucket has to look
         glide(m.x, m.y, m.z, yaw, 90.0F, this.gv2);
         double ldx = this.gv2[0], ldy = this.gv2[1], ldz = this.gv2[2];
         double nextY = y + ldy;
         double pushCost = this.bestPush(ldx, ldy, ldz, up, nextY, steerYaw);
         if (pushCost < Double.MAX_VALUE) {
            glide(ldx + this.pushX(this.bestYaw, this.bestPitch), ldy + this.pushY(this.bestPitch), ldz + this.pushZ(this.bestYaw, this.bestPitch),
               this.bestYaw, this.bestPitch, this.gv);
            if (!this.underCap(Math.hypot(this.gv[0], this.gv[2]))) {
               pushCost = Double.MAX_VALUE;
            }
         }
         glide(m.x, m.y, m.z, yaw, pitch, this.gv);
         double g1x = this.gv[0], g1y = this.gv[1], g1z = this.gv[2];
         float yaw2 = this.glideYaw(g1x, g1z);
         glide(g1x, g1y, g1z, yaw2, this.pitchFor(g1x, g1y, g1z, yaw2, this.tvy), this.gv);
         double waitCost = this.cost(this.gv[0], this.gv[1], this.gv[2], true);
         boolean safeDiveY = !this.highwayFlySetting.getValue() || !this.highwayCorridorValid
            || (nextY >= this.safeMinY && nextY <= this.safeMaxY);
         if (pushCost < waitCost) {
            if (safeDiveY && this.planColumn(player, nextY) && this.paperWindowOk(60L)) {
               pitch = 90.0F;
               this.plannedUp = up;
               this.plannedDirYaw = yaw;
               this.pvx = this.tvx;
               this.pvy = this.climbing == 0 ? this.vyStar(nextY) : this.tvy;
               this.pvz = this.tvz;
               this.burstAfterTick = true;
            } else {
               float seek = this.bandSeekPitch(m, y, yaw);
               if (!Float.isNaN(seek)) {
                  pitch = seek;
               }
            }
         }
      }

      if (!this.burstAfterTick && this.climbing == 0 && Math.abs(this.target - y) < 0.1D && inWaterBand(y) && this.pushReady(player, 100L)
            && m.horizontalDistance() * 0.98D + this.pushStrength <= this.speedCap() + 1.0E-6D) {
         pitch = this.pitchFor(m.x, m.y, m.z, yaw, (this.target - y + 0.0784D) / 1.98D);
      }
      if (!this.burstAfterTick && this.antiFloatDue()
            && (!this.highwayFlySetting.getValue() || !this.highwayCorridorValid || y > this.safeMinY + 0.15D)) {
         pitch = this.pitchFor(m.x, m.y, m.z, yaw, DIP_VY);
      }
      // a hair of yaw either way, so the look always differs from the last one sent and every move carries it
      this.movementYaw = yaw + (this.ticks % 2 == 0 ? 0.001F : -0.001F);
      this.movementPitch = pitch;
   }

   /**
    * Whether a push can be set up at this height: we have to be in the band just above a block layer, with either a
    * real full block under us to put the water on, or a block in the hotbar to pretend one.
    */
   private boolean planColumn(LocalPlayer player, double y) {
      double over = y - Math.floor(y - 1.889D);
      if (over < 1.895D || over >= 2.09D || !this.offhandSafe(player)) {
         return false;
      }
      Hotbar found = this.findItems(player);
      if (found == null) {
         return false;
      }

      int px = Mth.floor(player.getX());
      int pz = Mth.floor(player.getZ());
      int carpetY = Mth.floor(y - 1.889D);
      if (carpetY + 1 > mc().level.getMaxY()) {
         return false;
      }
      if (!mc().level.getBlockState(new BlockPos(px, carpetY + 1, pz)).isAir()) {
         return false;
      }

      BlockPos carpetPos = new BlockPos(px, carpetY, pz);
      BlockState carpetCell = mc().level.getBlockState(carpetPos);
      this.items = found;
      this.planCarpetY = carpetY;
      this.planDirect = !carpetCell.isAir();
      return this.planDirect
         ? carpetCell.isFaceSturdy(mc().level, carpetPos, Direction.UP)
            && carpetCell.getBlock().defaultBlockState().isCollisionShapeFullBlock(mc().level, BlockPos.ZERO)
         : found.block >= 0;
   }

   /**
    * The highest cruise height a push can be set up from: the pretend block has to fit under the build limit, so two
    * blocks over the top layer is already too high (first flight 2026-12-08: 35 ticks of W at y 321 in the overworld,
    * limit 319, without one push, speed 37 to 9 b/s).
    */
   private double pushCeiling() {
      return mc().level.getMaxY() + 1.03D;
   }

   private boolean offhandSafe(LocalPlayer player) {
      ItemStack offhand = player.getOffhandItem();
      return offhand.isEmpty() || offhand.is(Items.TOTEM_OF_UNDYING);
   }

   private static int nextSequence() {
      return ClientContext.worldStateManager.nextPredictionSequence();
   }

   private static void sendOffhandSwap() {
      mc().getConnection().send(new ServerboundPlayerActionPacket(
         ServerboundPlayerActionPacket.Action.SWAP_ITEM_WITH_OFFHAND, BlockPos.ZERO, Direction.DOWN, 0));
   }

   /** A click with a state id the server does not expect: it answers with the whole inventory, which undoes any slip. */
   private void sendInventoryResync(LocalPlayer player, int hotbarSlot) {
      if (hotbarSlot < 0 || hotbarSlot > 8 || player.isSprinting() || player.containerMenu != player.inventoryMenu || mc().gameMode == null) {
         return;
      }
      player.inventoryMenu.incrementStateId();
      mc().gameMode.handleInventoryMouseClick(0, 36 + hotbarSlot, hotbarSlot, ClickType.SWAP, player);
   }

   /**
    * The set-up of a push, sent after this tick's move: from here the ping answers are kept back, then the block
    * (when there is no real one) and the water are "used" with the item swapped to the off hand around each use.
    */
   private void sendBurst(LocalPlayer player) {
      ClientPacketListener con = mc().getConnection();
      if (con == null || this.items == null || !this.offhandSafe(player)) {
         return;
      }
      int px = Mth.floor(player.getX());
      int pz = Mth.floor(player.getZ());
      int oldServerSlot = this.currentServerSlot();
      synchronized (this.heldPongs) {
         this.holdPongsUntilMs = Math.max(this.holdPongsUntilMs, System.currentTimeMillis() + HOLD_PONGS_MS);
      }
      boolean placedPad = false;
      if (!this.planDirect && this.items.block >= 0) {
         this.holdSlot(this.items.block);
         sendOffhandSwap();
         con.send(new ServerboundUseItemOnPacket(InteractionHand.MAIN_HAND, topOf(px, this.planCarpetY, pz), nextSequence()));
         sendOffhandSwap();
         placedPad = true;
      }
      this.holdSlot(this.items.bucket);
      sendOffhandSwap();
      con.send(new ServerboundUseItemPacket(InteractionHand.MAIN_HAND, nextSequence(), placedPad ? this.movementYaw : this.lockedYaw, 90.0F));
      sendOffhandSwap();
      this.sendInventoryResync(player, this.items.bucket);
      if (oldServerSlot == this.items.trident) {
         this.holdSlot(this.items.trident == 0 ? 1 : 0);
      }
      this.holdSlot(this.items.trident);
      final boolean pad = placedPad;
      final int layer = this.planCarpetY;
      note(String.format(Locale.ROOT, "burst at y %.3f over layer %d, %s, look %.1f/%.1f", player.getY(), layer,
         pad ? "pretend block" : "real block", this.lockedYaw, this.lockedPitch));
   }

   private static BlockHitResult topOf(int x, int y, int z) {
      return new BlockHitResult(new Vec3(x + 0.5D, y + 1.0D, z + 0.5D), Direction.UP, new BlockPos(x, y, z), false);
   }

   /** The launch: release the trident for the other side, and add the launch to our own motion. */
   private void push(LocalPlayer player, float yaw, float pitch) {
      ClientPacketListener con = mc().getConnection();
      if (con == null || this.items == null) {
         return;
      }
      if (this.items.useItem >= 0) {
         this.holdSlot(this.items.useItem);
         con.send(new ServerboundUseItemPacket(InteractionHand.MAIN_HAND, nextSequence(), yaw, pitch));
         this.holdSlot(this.items.trident);
      }
      con.send(new ServerboundPlayerActionPacket(
         ServerboundPlayerActionPacket.Action.RELEASE_USE_ITEM, BlockPos.ZERO, Direction.DOWN, 0));

      float strength = EnchantmentHelper.getTridentSpinAttackStrength(player.getInventory().getItem(this.items.trident), player);
      float yawRad = yaw * ((float) Math.PI / 180.0F);
      float pitchRad = pitch * ((float) Math.PI / 180.0F);
      float cos = oldCos(pitchRad);
      float x = -oldSin(yawRad) * cos;
      float y = -oldSin(pitchRad);
      float z = oldCos(yawRad) * cos;
      float mult = strength / (float) Math.sqrt(x * x + y * y + z * z);
      player.push(x * mult, player.verticalCollision ? 0.0D : y * mult, z * mult);
      this.lastPushTick = this.ticks;
      this.lastPushMs = System.currentTimeMillis();
      note(String.format(Locale.ROOT, "push %.2f look %.1f/%.1f, speed after %.1f b/s", strength, yaw, pitch,
         player.getDeltaMovement().horizontalDistance() * 20.0D));
   }

   private double riptideBoost(LocalPlayer player) {
      int slot = this.items != null ? this.items.trident : this.pickTrident(player);
      if (slot < 0) {
         return 60.0D;
      }
      float level = EnchantmentHelper.getTridentSpinAttackStrength(player.getInventory().getItem(slot), player);
      return level > 0.0F ? level * 20.0F : 60.0D;
   }

   private int pickTrident(LocalPlayer player) {
      int best = -1;
      float bestLevel = 0.0F;
      for (int i = 0; i < 9; i++) {
         ItemStack stack = player.getInventory().getItem(i);
         if (!stack.is(Items.TRIDENT)) {
            continue;
         }
         float level = EnchantmentHelper.getTridentSpinAttackStrength(stack, player);
         if (level > bestLevel) {
            bestLevel = level;
            best = i;
         }
      }
      return best;
   }

   private boolean fakeBlockItem(ItemStack stack) {
      return stack.getItem() instanceof BlockItem item && !stack.is(Items.WATER_BUCKET)
         && item.getBlock().defaultBlockState().isCollisionShapeFullBlock(mc().level, BlockPos.ZERO);
   }

   /** What the hotbar still lacks for a push, for the module's info line; null when it is all there. */
   private String missing(LocalPlayer player) {
      boolean trident = this.pickTrident(player) >= 0;
      boolean bucket = false, primer = false;
      for (int i = 0; i < 9; i++) {
         ItemStack stack = player.getInventory().getItem(i);
         bucket |= stack.is(Items.WATER_BUCKET);
         primer |= stack.is(Items.SHIELD) || stack.is(Items.SPYGLASS) || stack.is(Items.GOAT_HORN);
      }
      if (!trident) {
         return "need Riptide trident";
      }
      if (!bucket) {
         return "need water bucket";
      }
      if (!primer) {
         return "need shield";
      }
      if (!this.offhandSafe(player)) {
         return "off hand: empty or totem";
      }
      // without a block to pretend with, a push is only possible two blocks over real ground: in open air the glide
      // just sinks until it gets there (first flight 2026-12-08: 22 of 22 pushes were over a real block)
      boolean blocks = false;
      for (int i = 0; i < 9; i++) {
         blocks |= this.fakeBlockItem(player.getInventory().getItem(i));
      }
      return blocks || !player.isFallFlying() ? null : "no blocks: pushes only over ground";
   }

   private Hotbar findItems(LocalPlayer player) {
      int trident = this.pickTrident(player);
      int bucket = -1, useItem = -1, block = -1;
      for (int i = 0; i < 9; i++) {
         ItemStack stack = player.getInventory().getItem(i);
         if (stack.is(Items.TRIDENT)) {
            continue;
         }
         if (stack.is(Items.WATER_BUCKET)) {
            bucket = i;
         } else if (useItem >= 0 || !stack.is(Items.SPYGLASS) && !stack.is(Items.SHIELD) && !stack.is(Items.GOAT_HORN)) {
            if (block < 0 && this.fakeBlockItem(stack)) {
               block = i;
            }
         } else {
            useItem = i;
         }
      }
      // no push without the item that is used right before the release: first flight 2026-12-08, 8 of 8 pushes
      // without one were set back on the next tick, 7 of 10 with a shield were accepted
      return trident < 0 || bucket < 0 || useItem < 0 ? null : new Hotbar(trident, bucket, useItem, block);
   }

   // ───────────────────────────────────────────── the server's own flying check

   private void markSure(long ms) {
      if (ms > this.lastSureMs) {
         this.lastSureMs = ms;
      }
   }

   private double ticksSinceSure(long now) {
      return (now - this.lastSureMs) / 50.0D;
   }

   private void resetFloatTracker() {
      long now = System.currentTimeMillis();
      this.sentFloating = true;
      this.dipStarted = false;
      this.sentDipRun = 0;
      this.lastSentY = Double.NaN;
      this.lastMoveSentMs = this.lastSureMs = now;
      this.groundNearSinceMs = -1L;
   }

   /**
    * Every move that goes out is judged the way the server judges it: level or rising in open air counts towards
    * its "flying is not enabled" kick, a fall of more than 1/32 or blocks around us does not.
    */
   private void trackSentMove(LocalPlayer player, ServerboundMovePlayerPacket packet) {
      long now = System.currentTimeMillis();
      boolean due = this.sentFloating && this.ticksSinceSure(now) >= DUE_TICKS;
      double dy = 0.0D;
      if (packet.hasPosition()) {
         double y = packet.getY(this.lastSentY);
         if (!Double.isNaN(this.lastSentY)) {
            dy = y - this.lastSentY;
         }
         this.lastSentY = y;
      }

      double x = packet.getX(player.getX());
      double y = Double.isNaN(this.lastSentY) ? player.getY() : this.lastSentY;
      double z = packet.getZ(player.getZ());
      if (!(dy < DIP_COUNTS) && !this.realBlocksAround(x, y, z)) {
         if (!this.sentFloating && now - this.lastMoveSentMs >= 100L) {
            this.markSure(this.lastMoveSentMs);
         }
         this.sentDipRun = 0;
         this.sentFloating = true;
         this.dipStarted = false;
      } else {
         this.sentDipRun++;
         if (this.sentDipRun == 1 && due) {
            this.dipStarted = true;
         }
         if (this.sentDipRun >= 2) {
            this.markSure(now);
            this.dipStarted = false;
         }
         this.sentFloating = false;
      }

      if (this.realGroundWithin(x, y, z, 1.5D)) {
         if (this.groundNearSinceMs < 0L) {
            this.groundNearSinceMs = now;
         } else if (now - this.groundNearSinceMs >= 1600L) {
            this.markSure(now - 1600L);
         }
      } else {
         this.groundNearSinceMs = -1L;
      }
      this.lastMoveSentMs = now;
   }

   private boolean realBlocksAround(double x, double y, double z) {
      BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
      for (int bx = Mth.floor(x - 0.3625D); bx <= Mth.floor(x + 0.3625D); bx++) {
         for (int by = Mth.floor(y - 0.6125D); by <= Mth.floor(y + 1.8625D); by++) {
            for (int bz = Mth.floor(z - 0.3625D); bz <= Mth.floor(z + 0.3625D); bz++) {
               if (!mc().level.getBlockState(pos.set(bx, by, bz)).isAir()) {
                  return true;
               }
            }
         }
      }
      return false;
   }

   private boolean realGroundWithin(double x, double y, double z, double depth) {
      BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
      for (int bx = Mth.floor(x - 0.3D); bx <= Mth.floor(x + 0.3D); bx++) {
         for (int bz = Mth.floor(z - 0.3D); bz <= Mth.floor(z + 0.3D); bz++) {
            for (int by = Mth.floor(y); by >= Mth.floor(y - depth - 1.0D); by--) {
               pos.set(bx, by, bz);
               BlockState state = mc().level.getBlockState(pos);
               if (state.isAir()) {
                  continue;
               }
               var shape = state.getCollisionShape(mc().level, pos);
               if (shape.isEmpty()) {
                  continue;
               }
               double top = by + shape.max(Direction.Axis.Y);
               if (top <= y + 1.0E-6D && top >= y - depth) {
                  return true;
               }
            }
         }
      }
      return false;
   }

   private boolean antiFloatDue() {
      long now = System.currentTimeMillis();
      return this.sentFloating ? this.ticksSinceSure(now) >= DUE_TICKS
         : this.dipStarted && this.sentDipRun == 1 && now - this.lastMoveSentMs < 100L;
   }

   // ───────────────────────────────────────────── when a push is allowed

   private boolean pushReady(LocalPlayer player, long leadMs) {
      return this.ticks - this.lastPushTick >= MIN_PUSH_TICKS
         && System.currentTimeMillis() - this.lastPushMs >= MIN_PUSH_MS - leadMs
         && this.ticks - this.lastSetbackTick > (this.setbackStreak >= 3 ? 40 : 3)
         && this.ticks != this.hoverDropTick
         && this.chunksAhead(player);
   }

   private boolean chunksAhead(LocalPlayer player) {
      if (mc().level == null) {
         return false;
      }
      Vec3 v = player.getDeltaMovement();
      double len = v.horizontalDistance();
      double ahead = Mth.clamp(len * 16.0D, 24.0D, 48.0D);
      if (!this.chunkLoadedAt(player.getX(), player.getZ())) {
         return false;
      }
      if (len <= 0.001D) {
         return true;
      }
      double ux = v.x / len, uz = v.z / len;
      return this.chunkLoadedAt(player.getX() + ux * ahead * 0.5D, player.getZ() + uz * ahead * 0.5D)
         && this.chunkLoadedAt(player.getX() + ux * ahead, player.getZ() + uz * ahead);
   }

   private boolean chunkLoadedAt(double x, double z) {
      return mc().level.getChunkSource().hasChunk(Mth.floor(x) >> 4, Mth.floor(z) >> 4);
   }

   private double speedCap() {
      double cap = this.maxSpeedSetting.getValue() >= NO_LIMIT ? Double.POSITIVE_INFINITY : this.maxSpeedSetting.getValue() / 20.0D;
      if (!Double.isNaN(this.steerCap)) {
         cap = Math.min(cap, this.steerCap);
      }
      return this.virtualGlide ? Math.min(cap, SWAP_SPEED_CAP) : cap;
   }

   private boolean underCap(double hs) {
      return hs <= this.speedCap() + 1.0E-6D;
   }

   /** The server drops item uses that come too close together; keep a push's uses out of that stretch. */
   private boolean paperWindowOk(long aheadMs) {
      long since = System.currentTimeMillis() + aheadMs - this.windowStart;
      return since < 220L || since >= 420L;
   }

   private static boolean inWaterBand(double y) {
      double over = y - Math.floor(y - 1.889D);
      return over >= 1.895D && over < 2.09D;
   }

   private boolean levelLookClear(LocalPlayer player) {
      Vec3 eye = player.getEyePosition();
      Vec3 end = eye.add(Vec3.directionFromRotation(this.lockedPitch, this.lockedYaw).scale(6.0D));
      BlockHitResult hit = mc().level.clip(new ClipContext(eye, end, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, player));
      return hit.getType() == HitResult.Type.MISS;
   }

   // ───────────────────────────────────────────── the arithmetic

   /** The vertical speed wanted at this height: towards the target layer, braking in time. */
   private double vyStar(double y) {
      if (this.highwayFlySetting.getValue() && this.highwayCorridorValid) {
         // inside a tunnel: gentle, and never faster than the room left to the floor or the roof
         double maxUp = Math.max(0.0D, (this.safeMaxY - y) * 0.45D);
         double maxDown = Math.max(0.0D, (y - this.safeMinY) * 0.45D);
         double desired = this.climbing > 0 ? 0.28D : (this.climbing < 0 ? -0.28D : Mth.clamp((this.target - y) * 0.45D, -0.28D, 0.28D));
         return Mth.clamp(desired, -maxDown, maxUp);
      }
      if (this.climbing > 0) {
         return this.climbSpeedSetting.getValue() / 20.0D;
      }
      if (this.climbing < 0) {
         return -this.descendSpeedSetting.getValue() / 20.0D;
      }
      double e = this.target - y;
      return e >= 0.0D ? Math.min(0.6D, Math.min(Math.sqrt(0.12D * e), 0.5D * e))
         : -Math.min(0.8D, Math.min(Math.sqrt(0.5D * -e), 0.5D * -e));
   }

   /** How far a velocity is from the wanted one: sideways error and falling short count, too slow counts most. */
   private double cost(double vx, double vy, double vz, boolean vertical) {
      double sp = Math.hypot(this.tvx, this.tvz);
      double ex = this.tvx - vx, ez = this.tvz - vz;
      double along, across;
      if (sp > 1.0E-9D) {
         double ux = this.tvx / sp, uz = this.tvz / sp;
         along = ex * ux + ez * uz;
         across = -ex * uz + ez * ux;
      } else {
         along = Math.hypot(ex, ez);
         across = 0.0D;
      }
      double slow = Math.max(0.0D, 1.5D - Math.hypot(vx, vz));
      double c = 4.0D * across * across + (along > 0.0D ? 1.5D * along * along : 0.0D) + 50.0D * slow * slow;
      return vertical ? c + 4.0D * (this.tvy - vy) * (this.tvy - vy) : c;
   }

   private float glideYaw(double vx, double vz) {
      double hs = Math.hypot(vx, vz);
      double floor = hs * 0.96D;
      float best = 0.0F;
      double bestCost = Double.MAX_VALUE;
      for (int pass = 0; pass < 2; pass++) {
         float from = pass == 0 ? 0.0F : best - 1.0F;
         float step = pass == 0 ? 1.0F : 0.05F;
         int count = pass == 0 ? 360 : 41;
         for (int i = 0; i < count; i++) {
            float yaw = from + i * step;
            double r = Math.toRadians(yaw);
            double nx = 0.99D * (0.9D * vx + 0.1D * hs * -Math.sin(r));
            double nz = 0.99D * (0.9D * vz + 0.1D * hs * Math.cos(r));
            if (Math.hypot(nx, nz) < floor - 1.0E-9D) {
               continue;
            }
            double c = this.cost(nx, 0.0D, nz, false);
            if (c < bestCost) {
               bestCost = c;
               best = yaw;
            }
         }
      }
      return best;
   }

   /** The pitch whose glide step ends closest to the wanted vertical speed. */
   private float pitchFor(double vx, double vy, double vz, float yaw, double want) {
      LocalPlayer player = mc().player;
      boolean guardCorridor = this.highwayFlySetting.getValue() && this.highwayCorridorValid && player != null;
      double curY = guardCorridor ? player.getY() : 0.0D;
      int steps = guardCorridor ? 280 : 600;
      float minPitch = guardCorridor ? -35.0F : -60.0F;
      float best = 0.0F;
      double bestErr = Double.MAX_VALUE;
      for (int i = 0; i <= steps; i++) {
         float pitch = minPitch + i * 0.25F;
         glide(vx, vy, vz, yaw, pitch, this.gv2);
         double err = (this.gv2[1] - want) * (this.gv2[1] - want) + 1.0E-7D * Math.abs(pitch);
         if (guardCorridor) {
            // a look that would take us out of the tunnel is as good as ruled out
            double y1 = curY + this.gv2[1];
            if (y1 < this.safeMinY) {
               err += 1000.0D + (this.safeMinY - y1) * 100.0D;
            } else if (y1 > this.safeMaxY) {
               err += 1000.0D + (y1 - this.safeMaxY) * 100.0D;
            }
         }
         if (err < bestErr) {
            bestErr = err;
            best = pitch;
         }
      }
      return best;
   }

   /** The launch direction that ends closest to the wanted velocity; leaves it in bestYaw / bestPitch. */
   private double bestPush(double vx, double vy, double vz, boolean up, double baseY, float steerYaw) {
      boolean hwGuard = this.highwayFlySetting.getValue() && this.highwayCorridorValid;
      float[] pitches = hwGuard ? HIGHWAY_PUSH_PITCHES : PUSH_PITCHES;
      double bestCost = Double.MAX_VALUE;
      for (float pitch : pitches) {
         if (!hwGuard && pitch < -3.0F && !up) {
            continue;
         }
         for (int pass = 0; pass < 2; pass++) {
            if (pass == 1 && pitch != this.bestPitch) {
               break;
            }
            float from = pass == 0 ? (hwGuard ? steerYaw - 15.0F : 0.0F) : this.bestYaw - 1.0F;
            float step = pass == 0 ? 1.0F : 0.1F;
            int count = pass == 0 ? (hwGuard ? 31 : 360) : 21;
            for (int i = 0; i < count; i++) {
               float yaw = from + i * step;
               glide(vx + this.pushX(yaw, pitch), vy + this.pushY(pitch), vz + this.pushZ(yaw, pitch), yaw, pitch, this.gv2);
               if (this.gv2[1] < -0.8D) {
                  continue;
               }
               if (hwGuard) {
                  // the launch tick and the glide tick behind it both have to stay inside the tunnel
                  double y1 = baseY + this.gv2[1];
                  if (y1 < this.safeMinY || y1 > this.safeMaxY) {
                     continue;
                  }
                  glide(this.gv2[0], this.gv2[1], this.gv2[2], yaw, 0.0F, this.gv);
                  double y2 = y1 + this.gv[1];
                  if (y2 < this.safeMinY - 0.05D || y2 > this.safeMaxY + 0.05D) {
                     continue;
                  }
               }
               double c = this.cost(this.gv2[0], this.gv2[1], this.gv2[2], true);
               if (c < bestCost) {
                  bestCost = c;
                  this.bestYaw = yaw;
                  this.bestPitch = pitch;
               }
            }
         }
      }
      return bestCost;
   }

   private double pushX(float yaw, float pitch) {
      return -Math.sin(Math.toRadians(yaw)) * Math.cos(Math.toRadians(pitch)) * this.pushStrength;
   }

   private double pushY(float pitch) {
      return -Math.sin(Math.toRadians(pitch)) * this.pushStrength;
   }

   private double pushZ(float yaw, float pitch) {
      return Math.cos(Math.toRadians(yaw)) * Math.cos(Math.toRadians(pitch)) * this.pushStrength;
   }

   /** A pitch that carries us into the band above some nearby block layer, when we are outside it. */
   private float bandSeekPitch(Vec3 m, double y, float yaw) {
      if (this.highwayFlySetting.getValue() && this.highwayCorridorValid) {
         // on a highway there is one layer to seek: the band over the floor
         double bandY = Mth.clamp(this.corridorFloorTop + 0.995D, this.safeMinY, this.safeMaxY);
         double want = (bandY - y + 0.0784D) / 1.98D;
         float pitch = this.pitchFor(m.x, m.y, m.z, yaw, want);
         glide(m.x, m.y, m.z, yaw, pitch, this.gv2);
         return Math.abs(this.gv2[1] - want) < 0.04D ? pitch : Float.NaN;
      }
      float best = Float.NaN;
      double bestOff = Double.MAX_VALUE;
      for (int k = Mth.floor(y) - 3; k <= Mth.floor(y) + 4; k++) {
         double want = (k + 0.995D - y + 0.0784D) / 1.98D;
         if (Math.abs(want - this.tvy) >= bestOff) {
            continue;
         }
         float pitch = this.pitchFor(m.x, m.y, m.z, yaw, want);
         glide(m.x, m.y, m.z, yaw, pitch, this.gv2);
         if (Math.abs(this.gv2[1] - want) < 0.04D) {
            bestOff = Math.abs(want - this.tvy);
            best = pitch;
         }
      }
      return best;
   }

   // ───────────────────────────────────────────── highway mode

   private boolean solidAt(BlockPos pos) {
      return !mc().level.getBlockState(pos).getCollisionShape(mc().level, pos).isEmpty();
   }

   /** The axis to fly (the setting, else the paving, else the nearest axis to the look) and where the floor is. */
   private void initHighwayState(LocalPlayer player) {
      this.highwayFloorY = this.detectFloorY(player);
      Highway choice = this.highwaySetting.getValue();
      if (choice == Highway.AUTO) {
         Highway detected = detectHighway(player, 20, this.highwayFloorY + 1);
         this.highwayYaw = detected != Highway.NONE ? detected.yaw : nearestAxisYaw(player.getYRot());
      } else if (choice.isAxis()) {
         this.highwayYaw = choice.yaw;
      } else {
         this.highwayYaw = nearestAxisYaw(player.getYRot());
      }
      this.highwayOriginX = player.getX();
      this.highwayOriginZ = player.getZ();
      if (this.highwayFlySetting.getValue()) {
         this.updateHighwayCorridor(player);
      }
   }

   private int detectFloorY(LocalPlayer player) {
      int feetY = Mth.floor(player.getY());
      int px = Mth.floor(player.getX());
      int pz = Mth.floor(player.getZ());
      for (int dy = 1; dy <= 6; dy++) {
         BlockPos check = new BlockPos(px, feetY - dy, pz);
         if (this.solidAt(check)) {
            return check.getY();
         }
      }
      return feetY - 1;
   }

   /** The floor under us and two ahead, the lowest roof over the next three blocks, and the heights safe to fly between. */
   private void updateHighwayCorridor(LocalPlayer player) {
      if (player == null || mc().level == null) {
         this.highwayCorridorValid = false;
         return;
      }
      double rad = Math.toRadians(this.highwayYaw);
      double dirX = -Math.sin(rad);
      double dirZ = Math.cos(rad);
      int baseX = Mth.floor(player.getX());
      int baseZ = Mth.floor(player.getZ());

      int floorY = Integer.MIN_VALUE;
      for (int ahead : new int[]{0, 2}) {
         int cx = Mth.floor(player.getX() + dirX * ahead);
         int cz = Mth.floor(player.getZ() + dirZ * ahead);
         for (int y = this.highwayFloorY + 2; y >= this.highwayFloorY - 2; y--) {
            if (this.solidAt(new BlockPos(cx, y, cz))) {
               floorY = Math.max(floorY, y);
               break;
            }
         }
      }
      if (floorY != Integer.MIN_VALUE && Math.abs(floorY - this.highwayFloorY) <= 2) {
         this.highwayFloorY = floorY;
      }

      this.corridorFloorTop = this.highwayFloorY + 1.0D;
      int tunnel = this.tunnelHeightSetting.getValue();
      int minRoofY = Integer.MAX_VALUE;
      int maxProbeRoof = this.highwayFloorY + tunnel + 1;
      for (int ahead = 0; ahead <= 3; ahead++) {
         int cx = ahead == 0 ? baseX : Mth.floor(player.getX() + dirX * ahead);
         int cz = ahead == 0 ? baseZ : Mth.floor(player.getZ() + dirZ * ahead);
         for (int y = this.highwayFloorY + 2; y <= maxProbeRoof; y++) {
            if (this.solidAt(new BlockPos(cx, y, cz))) {
               minRoofY = Math.min(minRoofY, y);
               break;
            }
         }
      }

      double maxCorridorRoof = this.corridorFloorTop + tunnel;
      this.corridorRoofBottom = minRoofY == Integer.MAX_VALUE ? maxCorridorRoof : Math.min(minRoofY, maxCorridorRoof);
      this.safeMinY = this.corridorFloorTop + 0.25D;
      // in chest swap flight the server has us standing: 1.8 tall, not the 0.6 of a glide
      boolean standing = this.virtualGlide || this.swapWanted(player);
      this.safeMaxY = Math.max(this.safeMinY + 0.25D, this.corridorRoofBottom - (standing ? 1.8D + 0.05D : 0.6D + 0.20D));
      this.highwayCorridorValid = true;
   }

   private double computeHighwayTargetY(LocalPlayer player) {
      if (!this.highwayCorridorValid) {
         return player.getY();
      }
      return Mth.clamp(this.corridorFloorTop + 0.99D, this.safeMinY, this.safeMaxY);
   }

   /** Degrees to add to the axis heading to come back to the middle: between the walls when both are seen, else to the line we started on. */
   private float computeHighwayYawCorrection(LocalPlayer player) {
      if (!this.autoCenterSetting.getValue() || player == null || mc().level == null) {
         return 0.0F;
      }
      double rad = Math.toRadians(this.highwayYaw);
      double dirX = -Math.sin(rad);
      double dirZ = Math.cos(rad);
      double rightX = -dirZ;
      double rightZ = dirX;

      int probeY = Mth.floor(this.corridorFloorTop) + 1;
      double leftWallDist = this.probeWallDistance(player, -rightX, -rightZ, probeY);
      double rightWallDist = this.probeWallDistance(player, rightX, rightZ, probeY);

      double px = player.getX();
      double pz = player.getZ();
      double latErr;
      if (leftWallDist > 0.0D && rightWallDist > 0.0D && (leftWallDist + rightWallDist) <= 10.0D) {
         latErr = (rightWallDist - leftWallDist) * 0.5D;
         this.highwayOriginX = px + rightX * latErr;
         this.highwayOriginZ = pz + rightZ * latErr;
      } else {
         latErr = (this.highwayOriginX - px) * rightX + (this.highwayOriginZ - pz) * rightZ;
      }

      Vec3 v = player.getDeltaMovement();
      double vLat = v.x * rightX + v.z * rightZ;
      if (Math.abs(latErr) < 0.06D && Math.abs(vLat) < 0.02D) {
         return 0.0F;
      }
      return Mth.clamp((float) (latErr * 18.0D - vLat * 22.0D), -18.0F, 18.0F);
   }

   private double probeWallDistance(LocalPlayer player, double unitX, double unitZ, int y) {
      double px = player.getX();
      double pz = player.getZ();
      BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
      for (double d = 0.5D; d <= 6.0D; d += 0.25D) {
         pos.set(Mth.floor(px + unitX * d), y, Mth.floor(pz + unitZ * d));
         if (this.solidAt(pos)) {
            return d;
         }
      }
      return -1.0D;
   }

   /** Something solid in the two blocks over the floor, within three blocks along the axis. */
   private boolean isHighwayBlockedAhead(LocalPlayer player) {
      if (player == null || mc().level == null) {
         return false;
      }
      double rad = Math.toRadians(this.highwayYaw);
      double dirX = -Math.sin(rad);
      double dirZ = Math.cos(rad);
      int baseY = Mth.floor(this.corridorFloorTop);
      BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
      for (int step = 1; step <= 3; step++) {
         int cx = Mth.floor(player.getX() + dirX * step);
         int cz = Mth.floor(player.getZ() + dirZ * step);
         for (int dy = 0; dy <= 1; dy++) {
            pos.set(cx, baseY + dy, cz);
            if (this.solidAt(pos)) {
               return true;
            }
         }
      }
      return false;
   }

   /** The axis with the most obsidian / bedrock paving within {@code scanRange} blocks at floor height, or NONE. */
   private static Highway detectHighway(LocalPlayer player, int scanRange, int targetY) {
      if (player == null || mc().level == null) {
         return Highway.NONE;
      }
      BlockPos center = player.blockPosition().atY(targetY - 1);
      float currentAxisYaw = nearestAxisYaw(player.getYRot());
      int maxScore = 0;
      Highway best = Highway.NONE;
      for (Highway axis : Highway.values()) {
         if (!axis.isAxis()) {
            continue;
         }
         int score = 0;
         for (int step = 1; step <= scanRange; step++) {
            BlockState state = mc().level.getBlockState(center.offset(axis.dx * step, 0, axis.dz * step));
            if (state.is(Blocks.OBSIDIAN) || state.is(Blocks.BEDROCK)) {
               score++;
            }
         }
         if (score > maxScore) {
            maxScore = score;
            best = axis;
         } else if (score == maxScore && maxScore > 0
               && Math.abs(Mth.wrapDegrees(axis.yaw - currentAxisYaw)) < Math.abs(Mth.wrapDegrees(best.yaw - currentAxisYaw))) {
            best = axis;
         }
      }
      return maxScore < Math.max(2, scanRange / 5) ? Highway.NONE : best;
   }

   private static float nearestAxisYaw(float yaw) {
      float snapped = Math.round(yaw / 45.0F) * 45.0F;
      float mod = snapped % 360.0F;
      return mod < 0.0F ? mod + 360.0F : mod;
   }

   /** One tick of the game's elytra physics. */
   private static void glide(double vx, double vy, double vz, float yaw, float pitch, double[] out) {
      double pr = Math.toRadians(pitch);
      double yr = Math.toRadians(yaw);
      double lx = -Math.sin(yr) * Math.cos(pr);
      double lz = Math.cos(yr) * Math.cos(pr);
      double hl = Math.sqrt(lx * lx + lz * lz);
      double hs = Math.sqrt(vx * vx + vz * vz);
      double cp = Math.cos(pr) * Math.cos(pr);
      vy += 0.08D * (-1.0D + cp * 0.75D);
      if (vy < 0.0D && hl > 0.0D) {
         double d = vy * -0.1D * cp;
         vx += lx * d / hl;
         vy += d;
         vz += lz * d / hl;
      }
      if (pr < 0.0D && hl > 0.0D) {
         double d = hs * -Math.sin(pr) * 0.04D;
         vx -= lx * d / hl;
         vy += d * 3.2D;
         vz -= lz * d / hl;
      }
      if (hl > 0.0D) {
         vx += (lx / hl * hs - vx) * 0.1D;
         vz += (lz / hl * hs - vz) * 0.1D;
      }
      out[0] = vx * 0.99D;
      out[1] = vy * 0.98D;
      out[2] = vz * 0.99D;
   }

   private static Vec3 glideStep(Vec3 v, float yaw, float pitch) {
      double pr = Math.toRadians(pitch);
      Vec3 look = Vec3.directionFromRotation(pitch, yaw);
      double hl = Math.sqrt(look.x * look.x + look.z * look.z);
      double hs = v.horizontalDistance();
      double cp = Math.cos(pr);
      cp = cp * cp * Math.min(1.0D, look.length() / 0.4D);
      v = v.add(0.0D, 0.08D * (-1.0D + cp * 0.75D), 0.0D);
      if (v.y < 0.0D && hl > 0.0D) {
         double d = v.y * -0.1D * cp;
         v = v.add(look.x * d / hl, d, look.z * d / hl);
      }
      if (pr < 0.0D && hl > 0.0D) {
         double d = hs * -Math.sin(pr) * 0.04D;
         v = v.add(-look.x * d / hl, d * 3.2D, -look.z * d / hl);
      }
      if (hl > 0.0D) {
         v = v.add((look.x / hl * hs - v.x) * 0.1D, 0.0D, (look.z / hl * hs - v.z) * 0.1D);
      }
      return v.multiply(0.99D, 0.98D, 0.99D);
   }

   /** Whether the path of a launch in this direction is free of blocks for the next second. */
   private boolean pushPathClear(LocalPlayer player, Vec3 v, float yaw, float pitch) {
      Vec3 after = v.add(pushVector(yaw, pitch, this.riptideBoost(player) / 20.0D));
      double len = after.length();
      if (len < 0.001D) {
         return true;
      }
      Vec3 dir = after.scale(1.0D / len);
      AABB box = player.getBoundingBox();
      double cx = (box.minX + box.maxX) / 2.0D;
      double cz = (box.minZ + box.maxZ) / 2.0D;
      for (double fy : new double[]{box.minY + 0.05D, box.maxY - 0.05D}) {
         Vec3 from = new Vec3(cx, fy, cz);
         BlockHitResult hit = mc().level.clip(new ClipContext(from, from.add(dir.scale(len * 20.0D + 4.0D)),
            ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, player));
         if (hit.getType() != HitResult.Type.MISS) {
            return false;
         }
      }
      return true;
   }

   private static Vec3 pushVector(float yaw, float pitch, double strength) {
      double y = Math.toRadians(yaw);
      double p = Math.toRadians(pitch);
      return new Vec3(-Math.sin(y) * Math.cos(p), -Math.sin(p), Math.cos(y) * Math.cos(p)).scale(strength);
   }

   /** The eight highway axes by the yaw that flies them; AUTO reads the paving, NONE takes the nearest axis to the look. */
   public enum Highway implements NamedEntry {
      NONE("None", Float.NaN, 0, 0),
      AUTO("Auto", Float.NaN, 0, 0),
      PLUS_Z("+Z", 0.0F, 0, 1),
      MINUS_X_PLUS_Z("-X +Z", 45.0F, -1, 1),
      MINUS_X("-X", 90.0F, -1, 0),
      MINUS_X_MINUS_Z("-X -Z", 135.0F, -1, -1),
      MINUS_Z("-Z", 180.0F, 0, -1),
      PLUS_X_MINUS_Z("+X -Z", 225.0F, 1, -1),
      PLUS_X("+X", 270.0F, 1, 0),
      PLUS_X_PLUS_Z("+X +Z", 315.0F, 1, 1);

      private final String displayName;
      final float yaw;
      final int dx;
      final int dz;

      Highway(String displayName, float yaw, int dx, int dz) {
         this.displayName = displayName;
         this.yaw = yaw;
         this.dx = dx;
         this.dz = dz;
      }

      @Override
      public String getName() {
         return this.displayName;
      }

      boolean isAxis() {
         return !Float.isNaN(this.yaw);
      }
   }

   private record Hotbar(int trident, int bucket, int useItem, int block) {
   }
}
