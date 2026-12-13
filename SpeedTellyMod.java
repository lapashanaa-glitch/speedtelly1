package com.example.speedtelly;

import net.minecraft.client.Minecraft;
import net.minecraft.client.entity.EntityPlayerSP;
import net.minecraft.client.gui.GuiScreen;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.settings.KeyBinding;
import net.minecraft.item.ItemBlock;
import net.minecraft.item.ItemStack;
import net.minecraft.util.*;
import net.minecraftforge.fml.client.registry.ClientRegistry;
import net.minecraftforge.fml.common.FMLCommonHandler;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.common.event.FMLInitializationEvent;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.common.gameevent.InputEvent;
import net.minecraftforge.fml.common.gameevent.TickEvent;
import org.lwjgl.input.Keyboard;

import java.io.*;
import java.util.LinkedList;
import java.util.Properties;
import java.util.Random;

@Mod(modid = "speedtelly", name = "Speed Telly Practice", version = "2.0", clientSideOnly = true)
public class SpeedTellyMod {

    // Адрес вашего сервера точно так, как он записан в списке серверов
    private static final String MY_SERVER = "sword.rip";

    private static final double REACH = 4.5;
    private static final double TAKEOFF = 0.25;   // точка прыжка от центра крайнего блока

    // ===== Настройки (меняются в меню на правый Shift) =====
    private boolean turnRight = true;
    private boolean heldMode = false;   // false = tap, true = held
    private boolean pattern3 = true;    // true: 3+1, 4+1...  false: только 3+1
    private boolean only4 = false;      // true: только 4+1
    private int startCps = 15;
    private int minCps = 19;
    private int maxCps = 25;
    private int clickAngle = 145;
    private int smooth = 5;             // 1 = резко, 10 = очень плавно
    private int startJump = 4;          // за сколько блоков до края прыгать в начале

    private enum State { OFF, APPROACH, HOP, RUN, AIR, UP }

    private static final class Place {
        final BlockPos support;
        final EnumFacing face;
        Place(BlockPos support, EnumFacing face) { this.support = support; this.face = face; }
        BlockPos target() { return support.offset(face); }
    }

    private final Minecraft mc = Minecraft.getMinecraft();
    private final Random random = new Random();
    private final KeyBinding key = new KeyBinding("Speed Telly", Keyboard.KEY_R, "Speed Telly");
    private final KeyBinding menuKey = new KeyBinding("Speed Telly menu", Keyboard.KEY_RSHIFT, "Speed Telly");
    private final LinkedList<Place> plan = new LinkedList<Place>();

    private State state = State.OFF;
    private String status = "выключен";
    private EnumFacing dir;
    private float forwardYaw;
    private float turn;        // на сколько градусов сейчас отвернулись от направления моста
    private BlockPos origin;   // крайний блок стартовой платформы
    private BlockPos tip;      // конец моста
    private int column;        // расстояние tip от origin по горизонтали
    private int cycle;         // 0 = первые четыре блока
    private boolean needUp;    // после ряда нужен блок сверху
    private int airTicks;
    private long nextClick;
    private long lastFrame;
    private File configFile;

    @Mod.EventHandler
    public void init(FMLInitializationEvent event) {
        ClientRegistry.registerKeyBinding(key);
        ClientRegistry.registerKeyBinding(menuKey);
        FMLCommonHandler.instance().bus().register(this);
        configFile = new File(mc.mcDataDir, "speedtelly.properties");
        load();
    }

    @SubscribeEvent
    public void onKey(InputEvent.KeyInputEvent event) {
        if (menuKey.isPressed()) {
            if (state != State.OFF) stop("выключен");
            mc.displayGuiScreen(new Menu());
        }
        if (key.isPressed()) {
            if (state != State.OFF) stop("выключен");
            else start();
        }
    }

    private boolean allowedHere() {
        if (mc.isSingleplayer()) return true;
        ServerData server = mc.getCurrentServerData();
        return server != null && server.serverIP.trim().equalsIgnoreCase(MY_SERVER);
    }

    private void start() {
        EntityPlayerSP p = mc.thePlayer;
        if (p == null) return;
        if (!allowedHere()) { status = "этот сервер не разрешён"; return; }
        if (!p.onGround || !holdBlocks()) { status = "встаньте на землю и возьмите блоки"; return; }

        dir = p.getHorizontalFacing();
        forwardYaw = dir.getHorizontalIndex() * 90F;

        BlockPos pos = new BlockPos(p.posX, p.posY - 0.5, p.posZ);
        if (mc.theWorld.isAirBlock(pos)) { status = "под ногами нет блока"; return; }
        int steps = 0;
        while (steps < 16 && !mc.theWorld.isAirBlock(pos.offset(dir))) {
            pos = pos.offset(dir);
            steps++;
        }
        if (steps >= 16) { status = "край платформы слишком далеко"; return; }

        origin = tip = pos;
        column = 0;
        cycle = 0;
        needUp = false;
        plan.clear();
        turn = 0;
        airTicks = 0;
        lastFrame = System.nanoTime();
        // совсем близко к краю - сразу строим, иначе сначала разбег и прыжок
        state = progress() > -2.0 ? State.RUN : State.APPROACH;
        status = "работает";
    }

    // ===================== Движение: 20 раз в секунду =====================
    @SubscribeEvent
    public void onTick(TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.START || state == State.OFF) return;
        EntityPlayerSP p = mc.thePlayer;
        if (p == null || mc.theWorld == null || mc.currentScreen != null || !allowedHere()) {
            stop("прерван");
            return;
        }
        if (p.posY < origin.getY() - 3) { stop("падение"); return; }
        if (!holdBlocks()) { stop("кончились блоки"); return; }

        removePlaced();
        boolean jump = false;
        boolean sneak = false;
        double top = tip.getY() + 1;   // высота, на которой сейчас идём

        switch (state) {
            case APPROACH:
                move(1);
                if (p.onGround && progress() >= 0.4 - startJump) {
                    jump = true;
                    state = State.HOP;
                    airTicks = 0;
                }
                break;

            case HOP:
                airTicks++;
                if (p.onGround && airTicks > 2) {
                    state = State.RUN;
                    move(1);
                } else {
                    move(airControl(0.1, top));
                }
                break;

            case RUN:
                move(1);
                if (p.onGround && Math.abs(turn) < 25F && progress() >= column + TAKEOFF) {
                    planRow();
                    jump = true;
                    state = State.AIR;
                    airTicks = 0;
                }
                break;

            case AIR:
                airTicks++;
                if (p.onGround && airTicks > 2) {
                    if (plan.isEmpty()) {
                        state = needUp ? State.UP : State.RUN;
                        move(needUp ? 0 : 1);
                    } else {
                        // не успели: крадёмся у края и достраиваем, не падая
                        sneak = true;
                        move(1);
                    }
                } else {
                    move(airControl(column - 0.4, top));
                }
                break;

            case UP: {
                // блок сверху: прыгаем у конца ряда и ставим его под себя
                double want = column - 0.1;
                double d = want - progress();
                if (p.posY >= top + 0.9 && p.onGround) {
                    tip = tip.up();
                    needUp = false;
                    plan.clear();
                    state = State.RUN;
                    move(1);
                    break;
                }
                if (p.onGround) {
                    move(d > 0.3 ? 1 : d < -0.3 ? -1 : 0);
                    double speed = p.motionX * dir.getFrontOffsetX() + p.motionZ * dir.getFrontOffsetZ();
                    if (Math.abs(progress() + speed * 3 - column) < 0.45) {
                        jump = true;
                        if (plan.isEmpty()) plan.add(new Place(tip, EnumFacing.UP));
                        airTicks = 0;
                    }
                } else {
                    airTicks++;
                    move(airControl(column, top + 1));
                }
                break;
            }

            default:
                break;
        }
        press(mc.gameSettings.keyBindSneak, sneak);
        press(mc.gameSettings.keyBindJump, jump);
    }

    private void planRow() {
        int length;
        if (cycle == 0) length = 4;
        else if (only4) length = 4;
        else if (pattern3) length = (cycle % 2 == 1) ? 3 : 4;
        else length = 3;
        needUp = cycle > 0;
        cycle++;

        for (int i = 0; i < length; i++) {
            plan.add(new Place(tip, dir));
            tip = tip.offset(dir);
            column++;
        }
        nextClick = 0;
    }

    private void removePlaced() {
        while (!plan.isEmpty() && !mc.theWorld.isAirBlock(plan.getFirst().target())) {
            plan.removeFirst();
        }
    }

    /** 1 = разгоняться, -1 = тормозить, 0 = лететь по инерции. */
    private int airControl(double target, double landY) {
        EntityPlayerSP p = mc.thePlayer;
        double y = p.posY, vy = p.motionY;
        double v = p.motionX * dir.getFrontOffsetX() + p.motionZ * dir.getFrontOffsetZ();
        double s = progress();
        for (int i = 0; i < 30; i++) {
            y += vy;
            s += v;
            vy = (vy - 0.08) * 0.98;
            v *= 0.91;
            if (vy < 0 && y <= landY) break;
        }
        if (s < target - 0.15) return 1;
        if (s > target + 0.15) return -1;
        return 0;
    }

    /** Нажимает WASD с учётом того, куда сейчас смотрит игрок. */
    private void move(int along) {
        EntityPlayerSP p = mc.thePlayer;
        double dx = dir.getFrontOffsetX(), dz = dir.getFrontOffsetZ();
        double lateral = (p.posX - origin.getX() - 0.5) * -dz + (p.posZ - origin.getZ() - 0.5) * dx;
        double fix = Math.abs(lateral) > 0.25 ? MathHelper.clamp_double(lateral * 4, -1, 1) : 0;

        double wx = dx * along + dz * fix;
        double wz = dz * along - dx * fix;

        double rad = Math.toRadians(p.rotationYaw);
        double forward = -wx * Math.sin(rad) + wz * Math.cos(rad);
        double left = wx * Math.cos(rad) + wz * Math.sin(rad);

        press(mc.gameSettings.keyBindForward, forward > 0.4);
        press(mc.gameSettings.keyBindBack, forward < -0.4);
        press(mc.gameSettings.keyBindLeft, left > 0.4);
        press(mc.gameSettings.keyBindRight, left < -0.4);
        press(mc.gameSettings.keyBindSprint, forward > 0.4);
        if (forward > 0.8 && !p.isSneaking()) p.setSprinting(true);
    }

    // ===================== Поворот и клики: каждый кадр =====================
    @SubscribeEvent
    public void onFrame(TickEvent.RenderTickEvent event) {
        if (event.phase != TickEvent.Phase.START || state == State.OFF) return;
        if (mc.thePlayer == null || mc.theWorld == null || mc.currentScreen != null) return;

        long now = System.nanoTime();
        float dt = Math.min((now - lastFrame) / 1.0e9F, 0.05F);
        lastFrame = now;
        removePlaced();

        Place next = plan.isEmpty() ? null : plan.getFirst();
        float wantTurn = 0;
        float wantPitch = 77F;

        if (next != null && state == State.AIR) {
            // смотрим строго назад, меняется только наклон - так камера не трясётся
            wantTurn = turnRight ? 180F : -180F;
            Vec3 eyes = mc.thePlayer.getPositionEyes(1.0F);
            BlockPos b = next.support;
            double faceAlong = (b.getX() - origin.getX()) * dir.getFrontOffsetX()
                             + (b.getZ() - origin.getZ()) * dir.getFrontOffsetZ() + 0.5;
            double ahead = (eyes.xCoord - origin.getX() - 0.5) * dir.getFrontOffsetX()
                         + (eyes.zCoord - origin.getZ() - 0.5) * dir.getFrontOffsetZ() - faceAlong;
            if (ahead > 0.01) {
                wantPitch = (float) Math.toDegrees(Math.atan2(eyes.yCoord - (b.getY() + 0.5), ahead));
            } else {
                wantPitch = 80F;
            }
        } else if (next != null && state == State.UP) {
            wantPitch = 90F;
        } else if (state == State.APPROACH || state == State.HOP) {
            wantPitch = 20F;
        }
        rotate(wantTurn, wantPitch, dt);

        if (next == null || (state != State.AIR && state != State.UP)) return;
        // пока поворачиваемся назад - не кликаем
        if (state == State.AIR && Math.abs(turn) < clickAngle) return;

        if (now < nextClick) return;
        if (!click(next)) return;          // мимо - пробуем на следующем же кадре
        removePlaced();
        int cps;
        if (heldMode) {
            cps = cycle <= 1 ? startCps : maxCps;           // held: ровный темп
        } else {
            cps = cycle <= 1 ? startCps
                    : minCps + random.nextInt(Math.max(0, maxCps - minCps) + 1);   // tap: разный темп
        }
        nextClick = now + 1000000000L / cps;
    }

    private boolean click(Place place) {
        EntityPlayerSP p = mc.thePlayer;
        Vec3 eyes = p.getPositionEyes(1.0F);
        float yr = -p.rotationYaw * 0.017453292F - (float) Math.PI;
        float pr = -p.rotationPitch * 0.017453292F;
        double cp = -MathHelper.cos(pr);
        Vec3 look = new Vec3(MathHelper.sin(yr) * cp, MathHelper.sin(pr), MathHelper.cos(yr) * cp);
        Vec3 end = eyes.addVector(look.xCoord * REACH, look.yCoord * REACH, look.zCoord * REACH);

        MovingObjectPosition hit = mc.theWorld.rayTraceBlocks(eyes, end);
        if (hit == null || hit.typeOfHit != MovingObjectPosition.MovingObjectType.BLOCK) return false;
        if (!hit.getBlockPos().equals(place.support) || hit.sideHit != place.face) return false;

        ItemStack stack = p.getHeldItem();
        if (!mc.playerController.onPlayerRightClick(p, mc.theWorld, stack,
                place.support, place.face, hit.hitVec)) return false;
        p.swingItem();
        if (stack.stackSize <= 0) p.inventory.mainInventory[p.inventory.currentItem] = null;
        return true;
    }

    /** Плавный поворот: в выбранную сторону и без рывков. */
    private void rotate(float wantTurn, float wantPitch, float dt) {
        EntityPlayerSP p = mc.thePlayer;
        float rate = 60F - smooth * 4F;                    // чем больше smooth, тем мягче
        float k = 1F - (float) Math.exp(-rate * dt);
        turn += (wantTurn - turn) * k;
        p.rotationYaw = forwardYaw + turn + MathHelper.wrapAngleTo180_float(0F)
                + 360F * Math.round((p.rotationYaw - forwardYaw - turn) / 360F);
        p.rotationPitch += (wantPitch - p.rotationPitch) * k;
        p.prevRotationYaw = p.rotationYaw;
        p.prevRotationPitch = p.rotationPitch;
    }

    // ===================== Вспомогательное =====================
    private double progress() {
        return (mc.thePlayer.posX - origin.getX() - 0.5) * dir.getFrontOffsetX()
             + (mc.thePlayer.posZ - origin.getZ() - 0.5) * dir.getFrontOffsetZ();
    }

    private boolean holdBlocks() {
        EntityPlayerSP p = mc.thePlayer;
        ItemStack held = p.getHeldItem();
        if (held != null && held.getItem() instanceof ItemBlock) return true;
        for (int i = 0; i < 9; i++) {
            ItemStack s = p.inventory.mainInventory[i];
            if (s != null && s.getItem() instanceof ItemBlock) {
                p.inventory.currentItem = i;
                return true;
            }
        }
        return false;
    }

    private void press(KeyBinding bind, boolean down) {
        KeyBinding.setKeyBindState(bind.getKeyCode(), down);
    }

    private void stop(String reason) {
        state = State.OFF;
        status = reason;
        plan.clear();
        press(mc.gameSettings.keyBindForward, false);
        press(mc.gameSettings.keyBindBack, false);
        press(mc.gameSettings.keyBindLeft, false);
        press(mc.gameSettings.keyBindRight, false);
        press(mc.gameSettings.keyBindJump, false);
        press(mc.gameSettings.keyBindSneak, false);
        press(mc.gameSettings.keyBindSprint, false);
    }

    // ===================== Сохранение настроек =====================
    private void load() {
        Properties c = new Properties();
        try {
            InputStream in = new FileInputStream(configFile);
            try { c.load(in); } finally { in.close(); }
            turnRight = Boolean.parseBoolean(c.getProperty("turnRight", "true"));
            heldMode = Boolean.parseBoolean(c.getProperty("heldMode", "false"));
            pattern3 = Boolean.parseBoolean(c.getProperty("pattern3", "true"));
            only4 = Boolean.parseBoolean(c.getProperty("only4", "false"));
            startCps = Integer.parseInt(c.getProperty("startCps", "15"));
            minCps = Integer.parseInt(c.getProperty("minCps", "19"));
            maxCps = Integer.parseInt(c.getProperty("maxCps", "25"));
            clickAngle = Integer.parseInt(c.getProperty("clickAngle", "145"));
            smooth = Integer.parseInt(c.getProperty("smooth", "5"));
            startJump = Integer.parseInt(c.getProperty("startJump", "4"));
        } catch (Exception ignored) {
            // файла ещё нет - остаются значения по умолчанию
        }
    }

    private void save() {
        Properties c = new Properties();
        c.setProperty("turnRight", String.valueOf(turnRight));
        c.setProperty("heldMode", String.valueOf(heldMode));
        c.setProperty("pattern3", String.valueOf(pattern3));
        c.setProperty("only4", String.valueOf(only4));
        c.setProperty("startCps", String.valueOf(startCps));
        c.setProperty("minCps", String.valueOf(minCps));
        c.setProperty("maxCps", String.valueOf(maxCps));
        c.setProperty("clickAngle", String.valueOf(clickAngle));
        c.setProperty("smooth", String.valueOf(smooth));
        c.setProperty("startJump", String.valueOf(startJump));
        try {
            OutputStream out = new FileOutputStream(configFile);
            try { c.store(out, "Speed Telly"); } finally { out.close(); }
        } catch (IOException ignored) {
            // настройки останутся до выхода из игры
        }
    }

    private static int limit(int v, int min, int max) {
        return Math.max(min, Math.min(max, v));
    }

    // ===================== ClickGUI =====================
    private class Menu extends GuiScreen {
        private static final int W = 220, H = 16, ROWS = 9;

        private String[] rows() {
            return new String[] {
                "Поворот: " + (turnRight ? "вправо" : "влево"),
                "Режим: " + (heldMode ? "Held speed telly" : "Tap speed telly"),
                "Ряды: " + (only4 ? "только 4+1" : pattern3 ? "3+1 и 4+1" : "только 3+1"),
                "CPS первых 4 блоков: " + startCps,
                "CPS спидов, минимум: " + minCps,
                "CPS спидов, максимум: " + maxCps,
                "Угол начала кликов: " + clickAngle,
                "Плавность камеры: " + smooth,
                "Прыжок в начале, блоков: " + startJump
            };
        }

        @Override
        public void drawScreen(int mouseX, int mouseY, float partialTicks) {
            int x = width / 2 - W / 2, y = height / 2 - (ROWS + 2) * H / 2;
            drawRect(x, y, x + W, y + H, 0xFF7B3FE4);
            drawCenteredString(fontRendererObj, "Speed Telly (" + status + ")", width / 2, y + 4, 0xFFFFFF);
            String[] rows = rows();
            for (int i = 0; i < rows.length; i++) {
                int ry = y + (i + 1) * H;
                boolean hover = mouseX >= x && mouseX < x + W && mouseY >= ry && mouseY < ry + H;
                drawRect(x, ry, x + W, ry + H, hover ? 0xE0404050 : 0xE0202028);
                drawString(fontRendererObj, rows[i], x + 6, ry + 4, 0xFFFFFF);
            }
            drawCenteredString(fontRendererObj, "ЛКМ: больше / сменить    ПКМ: меньше",
                    width / 2, y + (ROWS + 1) * H + 4, 0xAAAAAA);
        }

        @Override
        protected void mouseClicked(int mouseX, int mouseY, int button) throws IOException {
            int x = width / 2 - W / 2, y = height / 2 - (ROWS + 2) * H / 2;
            int row = (mouseY - y) / H - 1;
            if (mouseX < x || mouseX >= x + W || mouseY < y + H || row >= ROWS || button > 1) return;
            int d = button == 0 ? 1 : -1;
            switch (row) {
                case 0: turnRight = !turnRight; break;
                case 1: heldMode = !heldMode; break;
                case 2:
                    if (only4) { only4 = false; pattern3 = true; }
                    else if (pattern3) pattern3 = false;
                    else only4 = true;
                    break;
                case 3: startCps = limit(startCps + d, 5, 30); break;
                case 4: minCps = limit(minCps + d, 5, maxCps); break;
                case 5: maxCps = limit(maxCps + d, minCps, 40); break;
                case 6: clickAngle = limit(clickAngle + 5 * d, 90, 175); break;
                case 7: smooth = limit(smooth + d, 1, 10); break;
                case 8: startJump = limit(startJump + d, 2, 5); break;
                default: break;
            }
            save();
        }

        @Override
        protected void keyTyped(char c, int code) throws IOException {
            if (code == Keyboard.KEY_RSHIFT) mc.displayGuiScreen(null);
            else super.keyTyped(c, code);
        }

        @Override
        public boolean doesGuiPauseGame() {
            return false;
        }
    }
}
