# Christmas Gifft for Tman

**TridentFly** — elytra flight pushed by a Riptide trident. No water, no rockets. It flies on Grim
(tested against Grim 2.3.74 on a 1.21.4 server, joined as 1.20.6 through ViaFabricPlus) and reaches the
MaxSpeed setting; 80 blocks/second is the default.

This repository is the module source from the Disconnect client, published on its own. It is **not a
drop-in mod**: it uses Disconnect's module, settings and event classes. To use it in another client
(Meteor, your own Fabric mod, anything else), port it onto that client's equivalents — the section
[Hooks you need](#hooks-you-need) says exactly where each event has to fire and what the module does
with it.

The push technique is from **TridentFly in [Christmas Gift](https://gitlab.com/victor3423/christmas-gift)
1.0.2 by crabs3 and victor** (CC0). This is a rewrite of it on a different client's event model, with
the glide planner, speed floor, hover, highway mode and chest swap added.

## How a push works

Grim keeps its own copy of the world and of your inventory, and both only advance when you answer its
pings. One push uses that:

1. Ping answers are held back.
2. In one batch: the held item is swapped to the off hand, then a block and a water bucket are "used".
   The server sees an empty main hand and places nothing. Grim still has the items in that hand, so in
   its copy a block and a water source appear under you.
3. One tick later the trident is released. Grim finds you at the surface of its water and allows a
   Riptide launch. The server launches nothing, so the launch is applied to your own motion here.
4. The answers go out and Grim's copy is corrected.

Between pushes it is plain elytra glide. Each tick the module picks the look direction the glide
physics runs on — not the camera — to hold your height and heading, and takes a push whenever a push
gets closer to the velocity you asked for than waiting does. Grim's water only counts in a narrow band
above a block layer, so the glide holds `layer + 0.03` and pushes are only planned inside that band.

## What you need in the hotbar

- a Riptide trident
- a water bucket
- a shield, spyglass or goat horn — used right before each release; without one every push is set back
- two or more full blocks, for pushes over open air where there is no real block under you to put the
  water on (`AutoBlocks` pulls a stack up from the inventory when the hotbar has none)

The off hand must be empty or hold a totem.

## Controls

Move keys steer, jump climbs, sneak descends. With `Hover` on, no key held means stand still in the
air: no movement packet is sent at all, apart from a short dip every two seconds for the server's own
floating check.

## Modes

**HighwayFly.** The heading locks onto a highway axis — read off the obsidian or bedrock paving, or the
nearest of the eight axes — and the height is kept inside the tunnel. `AutoCenter` steers back to the
middle of the corridor, back brakes, left and right nudge the heading.

**ChestSwap** (off by default). Fly with the chestplate on. The elytra sits in the hotbar and is
clicked onto the chest only for the instant of each glide start, then clicked off again. The server
ends that glide a tick later, Grim when you answer the ping in front of its "not gliding" flag — so the
next start goes out on the first move after that answer, never before it, and never while answers are
held for a push. A start sent while Grim still has you gliding is a violation that never decays, which
is the whole reason for that ordering. Without a server-side glide the server's own speed check is the
non-gliding one, so speed is capped under 9.5 blocks a tick.

## No launch from a dead stop

Launches below `MIN_PUSH_SPEED` (0.03 blocks a tick) are refused. Measured over two flights: 29 of 31
launches from under 0.32 b/s were set back, against 19 of 353 at speed with no setback in the preceding
three seconds — and every refused launch makes the next ones fail more often (47 of 209 within three
seconds of a setback). 0.34 to 0.37 b/s passed 7 of 7. With next to no speed the glide first flies
level and lets a little height turn into speed.

## Settings

| Setting | Default | What it does |
|---|---|---|
| AutoTakeoff | on | Starts the glide for you, and re-starts it in chest swap flight. |
| MaxSpeed | 80 b/s | Horizontal speed limit. The top of the slider (720) means no limit. |
| Hover | on | No key held holds position in the air instead of gliding forward. |
| ClimbSpeed | 12 b/s | How fast jump climbs. Paid for in forward speed — the glide turns speed into height. |
| DescendSpeed | 16 b/s | How fast sneak descends. |
| AutoBlocks | on | Pulls a stack of full blocks into the hotbar when it has none, for open-air pushes. |
| ChestSwap | off | Keep the chestplate on; the elytra is clicked on only around each glide start. Needs AutoTakeoff. |
| HighwayFly | off | Lock the heading to a highway axis and stay inside the tunnel. |
| Highway | Auto | Which axis: Auto reads the paving, or pick one of the eight. |
| AutoCenter | on | Highway mode: steer back to the middle of the corridor. |
| TunnelHeight | 3 | Highway mode: the corridor height to fly inside. |

## Hooks you need

Port these seven, with this timing. Inject points are given for a 1.21.11 Mojang-mapped client.

| Event in the source | Where it must fire | What the module does with it |
|---|---|---|
| `LocalPlayerPreTickEvent` | `LocalPlayer.tick()`, immediately **before** the `AbstractClientPlayer.tick()` super call. | The whole plan for the tick: reads keys, decides glide look, height band and whether this tick pushes, and sends the push batch. |
| `LivingEntityRotationEvent` | `LivingEntity.travel()` HEAD, local player only. Carries the view yaw and pitch; cancelling it replaces the entity's yaw and pitch for the length of the `travel` call, restored at TAIL. `isJump()` marks the copy posted from `jumpFromGround`. | Runs the glide on the planned look instead of the camera's. |
| `LocalPlayerMoveEvent` | `LocalPlayer.move(MoverType, Vec3)` HEAD, with a **mutable** velocity the handler can overwrite, and cancellable. | Applies the launch velocity and the hover's zero move. |
| `LocalPlayerSendPositionEvent` | `LocalPlayer.sendPosition()`: a `Pre` stage before the movement packet is built, with mutable x/y/z/yaw/pitch/onGround, and a `Post` stage at RETURN. | Writes the position actually sent, and runs the after-the-move step the instant the packet is out. |
| `LocalPlayerTickEvent` | `LocalPlayer.tick()` RETURN — after movement and after the position packet. | The same after-the-move step, for ticks where no position was sent. |
| `PacketEvent.Send` | Around every outgoing packet, cancellable. It must also fire for packets sent from the **network thread**. | Holds `ServerboundPongPacket` back for the length of a push and releases them after, and keeps the slot the server believes in step. |
| `PacketEvent.Receive` | Around every incoming packet. | Watches `ClientboundPlayerPositionPacket` for setbacks and `ClientboundSetEntityDataPacket` for the glide flag. |
| `MinecraftDisconnectEvent` | On leaving a world. | Clears state. |

Three other references, all shallow:

- `ClientAccess.disconnectMinecraft` is `Minecraft.getInstance()`.
- `ClientContext.worldStateManager.nextPredictionSequence()` returns the next block-prediction sequence
  number — `((ClientLevelAccessor) level).getPendingUpdateManager().startPredicting()`, closed, then
  `currentSequence()`. The use-item-on packets in the push batch need it.
- `FlightRecBridge.note(Supplier<String>)` is debug logging into a separate recorder mod, and
  `ChatUtils.printChat` is a chat line. Both can be dropped or pointed at anything.

`Steer` and the static `STEER` field are the hook another module flies this one through: stamp it with
the player's tick count and give a heading, a height, a speed cap, `noPush`, or `drop` to stop the glide
starts and fall.

## Known issues

- Setbacks still happen at the start of a flight while speed is building; the speed floor cut most of
  them, not all.
- A setback inside the push window leaves Grim's copy of the world holding the ghost block until the
  answers flush; the next push after a setback fails more often than one in clean flight.
- Grim can close this at any time. Once it does, the module stops working.

## License

MIT. See [LICENSE](LICENSE). The original TridentFly it derives from is CC0.
