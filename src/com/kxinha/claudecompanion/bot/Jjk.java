package com.kxinha.claudecompanion.bot;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.LevelAccessor;

/**
 * Jujutsu Craft support. The companion has no keyboard, so it calls pressAction of the mod's key messages,
 * which is exactly what the server runs when a player's key press arrives (type 0 press, 1 release).
 * Reflection only, so the companion still loads without Jujutsu Craft. Every method runs on the server thread.
 */
final class Jjk {
    private static final String NET = "net.mcreator.jujutsucraft.network.";
    private static final String CHANGE = "KeyChangeTechniqueMessage";
    private static final String USE = "KeyStartTechniqueMessage";
    private static final String HEAL = "KeyReverseCursedTechniqueMessage";
    private static final int DOMAIN = 20;
    private static final int CLOSE_DOMAIN = 21;

    record Tech(int number, String name, long cost) {
        @Override public String toString() {
            return "#" + number + " " + name + " (cost " + cost + ")";
        }
    }

    /** A technique whose key is being held. */
    record Cast(Tech tech, LivingEntity target, long powerBefore, float healthBefore) {}

    /** Which character each companion was last set up for. */
    private static final Map<UUID, Long> SET_UP = new ConcurrentHashMap<>();

    private Jjk() {}

    static boolean loaded() {
        try {
            Class.forName(NET + USE, false, Jjk.class.getClassLoader());
            return true;
        } catch (ClassNotFoundException e) {
            return false;
        }
    }

    private static void press(String message, ServerPlayer p, int type) {
        try {
            Class.forName(NET + message).getMethod("pressAction", Player.class, int.class, int.class).invoke(null, p, type, 0);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Jujutsu Craft key " + message + " failed: " + (e.getCause() == null ? e : e.getCause()));
        }
    }

    private static Object variable(ServerPlayer p, String field) {
        try {
            Object vars = variables(p);
            return vars.getClass().getField(field).get(vars);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Could not read Jujutsu Craft data: " + e);
        }
    }

    private static Object variables(ServerPlayer p) {
        try {
            Object capability = Class.forName(NET + "JujutsucraftModVariables").getField("PLAYER_VARIABLES_CAPABILITY").get(null);
            Class<?> type = Class.forName("net.minecraftforge.common.capabilities.Capability");
            Object optional = p.getClass().getMethod("getCapability", type).invoke(p, capability);
            Object vars = Class.forName("net.minecraftforge.common.util.LazyOptional").getMethod("orElse", Object.class)
                    .invoke(optional, new Object[]{null});
            if (vars == null) throw new IllegalStateException("No Jujutsu Craft data on this player.");
            return vars;
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Could not read Jujutsu Craft data: " + e);
        }
    }

    private static long number(ServerPlayer p, String field) {
        return Math.round((Double) variable(p, field));
    }

    private static Tech selected(ServerPlayer p) {
        return new Tech((int) number(p, "PlayerSelectCurseTechnique"), String.valueOf(variable(p, "PlayerSelectCurseTechniqueName")),
                number(p, "PlayerSelectCurseTechniqueCost"));
    }

    /** Steps through the technique wheel once, then puts the selection back. */
    private static List<Tech> wheel(ServerPlayer p) {
        p.setShiftKeyDown(false);
        Tech start = selected(p);
        List<Tech> all = new ArrayList<>();
        Set<Integer> seen = new HashSet<>();
        for (int i = 0; i < 40; i++) {
            press(CHANGE, p, 0);
            Tech t = selected(p);
            if (!seen.add(t.number())) break;
            all.add(t);
        }
        moveTo(p, start.number());
        all.sort(Comparator.comparingInt(Tech::number));
        return all;
    }

    private static boolean moveTo(ServerPlayer p, int number) {
        for (int i = 0; i < 40 && selected(p).number() != number; i++) press(CHANGE, p, 0);
        return selected(p).number() == number;
    }

    private static String plain(String s) {
        return Normalizer.normalize(s, Normalizer.Form.NFD).replaceAll("\\p{M}", "").toLowerCase(Locale.ROOT).strip();
    }

    /** By number or part of the name. */
    private static Tech select(ServerPlayer p, String wanted) {
        String w = plain(wanted).replaceFirst("^#", "");
        for (Tech t : wheel(p)) {
            boolean match = w.matches("\\d+") ? t.number() == Integer.parseInt(w) : plain(t.name()).contains(w);
            if (match && moveTo(p, t.number())) return t;
        }
        throw new IllegalArgumentException("No technique matches \"" + wanted + "\". Call jujutsu_techniques to see them.");
    }

    private static void requireCharacter(ServerPlayer p, String me, String owner) {
        if (number(p, "PlayerCurseTechnique") == 0) {
            throw new IllegalStateException("You have no cursed technique yet. Ask " + owner + " to type /settechnique " + me
                    + " <number> (1 is Sukuna, 2 is Gojo).");
        }
        setUp(p);
    }

    /**
     * The technique book works out the maximum cursed power after picking a character, /settechnique does not and
     * leaves almost none. Does what the book does: PlayerFlag_A asks for a new character, PlayerFlag_B false also
     * refills the power, so that only happens the first time.
     */
    private static void setUp(ServerPlayer p) {
        long character = number(p, "PlayerCurseTechnique");
        Long last = SET_UP.get(p.getUUID());
        // 200 is the mod's normal base. A companion that already has it was set up before the game was restarted.
        boolean fresh = number(p, "PlayerCursePowerFormer") < 200;
        if (character < 0 || (last == null ? !fresh : last == character)) {
            SET_UP.put(p.getUUID(), character);
            return;
        }
        try {
            Object vars = variables(p);
            vars.getClass().getField("PlayerFlag_A").setBoolean(vars, true);
            vars.getClass().getField("PlayerFlag_B").setBoolean(vars, !fresh);
            Class.forName("net.mcreator.jujutsucraft.procedures.WhenRespawnProcedure")
                    .getMethod("execute", LevelAccessor.class, double.class, double.class, double.class, Entity.class)
                    .invoke(null, p.level(), p.getX(), p.getY(), p.getZ(), p);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Jujutsu Craft character setup failed: " + (e.getCause() == null ? e : e.getCause()));
        }
        SET_UP.put(p.getUUID(), number(p, "PlayerCurseTechnique"));
    }

    private static String effects(ServerPlayer p) {
        StringBuilder b = new StringBuilder();
        for (MobEffectInstance e : p.getActiveEffects()) {
            String id = e.getDescriptionId();
            if (!id.startsWith("effect.jujutsucraft.")) continue;
            if (b.length() > 0) b.append(", ");
            b.append(id.substring("effect.jujutsucraft.".length())).append(' ').append(e.getDuration() / 20).append('s');
        }
        return b.length() == 0 ? "none" : b.toString();
    }

    private static boolean active(ServerPlayer p, String effect) {
        for (MobEffectInstance e : p.getActiveEffects()) {
            if (e.getDescriptionId().equals("effect.jujutsucraft." + effect)) return true;
        }
        return false;
    }

    static String describe(ServerPlayer p, String me, String owner, String select) {
        requireCharacter(p, me, owner);
        String done = select.isBlank() ? "" : "Selected " + select(p, select) + ".\n";
        List<Tech> all = wheel(p);
        StringBuilder b = new StringBuilder(done);
        b.append("Character ").append(number(p, "PlayerCurseTechnique")).append(", cursed power ").append(number(p, "PlayerCursePower"))
                .append(" of ").append(number(p, "PlayerCursePowerMAX")).append(", selected ").append(selected(p)).append(", effects: ").append(effects(p)).append(".\nTechniques:");
        for (Tech t : all) b.append("\n").append(t);
        return b.toString();
    }

    /** Selects, aims and presses the technique key. */
    static Cast begin(ServerPlayer p, String me, String owner, String technique, String target) {
        requireCharacter(p, me, owner);
        Tech tech = technique.isBlank() ? selected(p) : select(p, technique);
        if (tech.number() == 0) throw new IllegalStateException("No technique is selected. Pass technique.");
        if (tech.number() != CLOSE_DOMAIN) for (String busy : new String[]{"cooldown_time", "unstable", "cursed_technique"}) {
            if (active(p, busy)) throw new IllegalStateException("Cannot cast yet, active effects: " + effects(p) + ". Wait a few seconds.");
        }
        LivingEntity aim = find(p, target);
        if (aim != null) Body.lookAt(p, aim);
        p.setShiftKeyDown(false);
        long power = number(p, "PlayerCursePower");
        float health = aim == null ? 0 : aim.getHealth();
        press(USE, p, 0);
        if (!casting(p)) {
            press(USE, p, 1);
            throw new IllegalStateException(tech + " did not start. " + (tech.cost() > power
                    ? "Not enough cursed power: you have " + power + ". It comes back with time."
                    : "Active effects: " + effects(p) + ". Wait a few seconds or use another technique."));
        }
        return new Cast(tech, aim, power, health);
    }

    /** The domain is technique 20 of the wheel, there only once it is mastered. */
    static Cast beginDomain(ServerPlayer p, String me, String owner, boolean close, boolean playersAgreed) {
        requireCharacter(p, me, owner);
        if (close) {
            if (!active(p, "domain_expansion")) throw new IllegalStateException("Your domain is not open.");
            return begin(p, me, owner, String.valueOf(CLOSE_DOMAIN), "");
        }
        if (active(p, "domain_expansion")) throw new IllegalStateException("Your domain is already open.");
        Tech domain = wheel(p).stream().filter(t -> t.number() == DOMAIN).findFirst().orElse(null);
        if (domain == null) {
            throw new IllegalStateException("You have not mastered domain expansion. " + owner
                    + " can unlock it with /advancement grant " + me + " only jujutsucraft:mastery_domain_expansion");
        }
        if (domain.cost() > number(p, "PlayerCursePowerMAX")) {
            throw new IllegalStateException(domain + " needs more cursed power than your maximum of " + number(p, "PlayerCursePowerMAX")
                    + ". It grows with your sorcerer grade. " + owner + " can raise it with /advancement grant " + me + " only jujutsucraft:sorcerer_grade_2");
        }
        if (!playersAgreed) {
            for (Player other : p.level().players()) {
                if (other != p && !other.isSpectator() && !other.isCreative() && other.distanceTo(p) < 48) {
                    throw new IllegalStateException(other.getName().getString() + " is " + Math.round(other.distanceTo(p))
                            + " blocks away and your domain can kill them at once. Tell them to go 48 blocks away. "
                            + "Pass players_agreed only after they say in chat that they want to stay.");
                }
            }
        }
        return begin(p, me, owner, String.valueOf(DOMAIN), "");
    }

    /** Holds the reverse cursed technique key. */
    static float beginHeal(ServerPlayer p, String me, String owner) {
        requireCharacter(p, me, owner);
        if (p.getHealth() >= p.getMaxHealth()) throw new IllegalStateException("Your health is already full.");
        if (casting(p)) throw new IllegalStateException("You are still casting a technique.");
        if (number(p, "PlayerCursePower") < 10) throw new IllegalStateException("Not enough cursed power. It comes back with time.");
        press(HEAL, p, 0);
        if (!healing(p)) {
            press(HEAL, p, 1);
            throw new IllegalStateException("You have not mastered the reverse cursed technique. " + owner
                    + " can unlock it with /advancement grant " + me + " only jujutsucraft:reverse_cursed_technique_1");
        }
        return p.getHealth();
    }

    static boolean healing(ServerPlayer p) {
        return active(p, "reverse_cursed_technique") && p.isAlive() && p.getHealth() < p.getMaxHealth();
    }

    static String endHeal(ServerPlayer p, float before) {
        press(HEAL, p, 1);
        return "Reverse cursed technique: health " + Math.round(before) + " to " + Math.round(p.getHealth()) + " of "
                + Math.round(p.getMaxHealth()) + ", cursed power " + number(p, "PlayerCursePower") + ".";
    }

    /** The mod keeps this effect on while a technique runs. */
    static boolean casting(ServerPlayer p) {
        return active(p, "cursed_technique");
    }

    static void aim(ServerPlayer p, Cast cast) {
        if (cast.target() != null && cast.target().isAlive()) Body.lookAt(p, cast.target());
    }

    static void release(ServerPlayer p) {
        press(USE, p, 1);
    }

    static String domainReport(ServerPlayer p, boolean close) {
        boolean open = active(p, "domain_expansion");
        if (open == close) throw new IllegalStateException(close ? "Your domain is still open." : "The domain did not open, effects: " + effects(p) + ".");
        return (close ? "Your domain is closed." : "Your domain is open. Close it with close true.") + " Cursed power "
                + number(p, "PlayerCursePower") + ", effects: " + effects(p) + ".";
    }

    static String report(ServerPlayer p, Cast cast) {
        long power = number(p, "PlayerCursePower");
        StringBuilder b = new StringBuilder(casting(p) ? "Still casting " : "Cast ").append(cast.tech()).append(cast.target() == null ? " with no target"
                : " at " + cast.target().getName().getString() + (cast.target().isAlive()
                        ? " (health " + Math.round(cast.healthBefore()) + " to " + Math.round(cast.target().getHealth()) + ")" : " (it died)"));
        b.append(". Cursed power ").append(cast.powerBefore()).append(" to ").append(power).append(", effects: ").append(effects(p)).append('.');
        return b.toString();
    }

    /** A mob by name, or the nearest hostile one. Players are never picked. */
    private static LivingEntity find(ServerPlayer p, String wanted) {
        String w = plain(wanted).replace(':', '.').replace(' ', '_');
        List<LivingEntity> near = p.level().getEntitiesOfClass(LivingEntity.class, p.getBoundingBox().inflate(48),
                e -> e != p && e.isAlive() && !(e instanceof Player));
        near.sort(Comparator.comparingDouble(e -> e.distanceToSqr(p)));
        for (LivingEntity e : near) {
            if (w.isEmpty() ? e instanceof Enemy
                    : e.getType().getDescriptionId().contains(w) || plain(e.getName().getString()).replace(' ', '_').contains(w)) return e;
        }
        if (!w.isEmpty()) throw new IllegalArgumentException("No mob called \"" + wanted + "\" within 48 blocks.");
        return null;
    }
}
