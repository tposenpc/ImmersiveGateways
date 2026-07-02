package net.conczin.immersive_gateways.compat;

import net.conczin.immersive_gateways.Common;
import net.conczin.immersive_gateways.data.PortalDataManager;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Comparator;
import java.util.Objects;

public final class ImmersivePortalsBridge {
    private static final String PORTAL_CLASS_NAME = "qouteall.imm_ptl.core.portal.Portal";
    private static final String PORTAL_API_CLASS_NAME = "qouteall.imm_ptl.core.api.PortalAPI";
    private static final String PORTAL_TAG_PREFIX = "immersive_gateways:";
    private static final double DEDUPE_RADIUS = 8.0D;

    private static final ImmersivePortalsBridge INSTANCE = create();

    private final Class<?> portalClass;
    private final Field portalTagField;
    private final Method setPortalOrthodoxShapeMethod;
    private final Method createReversePortalMethod;
    private final Method teleportEntityMethod;
    private final Object portalEntityType;

    private ImmersivePortalsBridge(
            Class<?> portalClass,
            Field portalTagField,
            Method setPortalOrthodoxShapeMethod,
            Method createReversePortalMethod,
            Method teleportEntityMethod,
            Object portalEntityType
    ) {
        this.portalClass = portalClass;
        this.portalTagField = portalTagField;
        this.setPortalOrthodoxShapeMethod = setPortalOrthodoxShapeMethod;
        this.createReversePortalMethod = createReversePortalMethod;
        this.teleportEntityMethod = teleportEntityMethod;
        this.portalEntityType = portalEntityType;
    }

    private static ImmersivePortalsBridge create() {
        try {
            Class<?> portalClass = Class.forName(PORTAL_CLASS_NAME);
            Class<?> portalApiClass = Class.forName(PORTAL_API_CLASS_NAME);
            Field portalTagField = portalClass.getField("portalTag");
            Field entityTypeField = portalClass.getField("ENTITY_TYPE");
            Method setPortalOrthodoxShapeMethod = portalApiClass.getMethod(
                    "setPortalOrthodoxShape",
                    portalClass,
                    Direction.class,
                    AABB.class
            );
            Method createReversePortalMethod = portalApiClass.getMethod("createReversePortal", portalClass);
            Method teleportEntityMethod = portalApiClass.getMethod(
                    "teleportEntity",
                    Entity.class,
                    ServerLevel.class,
                    Vec3.class
            );
            Object portalEntityType = entityTypeField.get(null);
            Common.LOGGER.info("Immersive Portals detected, bridge enabled");
            return new ImmersivePortalsBridge(
                    portalClass,
                    portalTagField,
                    setPortalOrthodoxShapeMethod,
                    createReversePortalMethod,
                    teleportEntityMethod,
                    portalEntityType
            );
        } catch (Exception ignored) {
            return null;
        }
    }

    public static ImmersivePortalsBridge get() {
        return INSTANCE;
    }

    public boolean isEnabled() {
        return this == INSTANCE && INSTANCE != null;
    }

    public boolean teleportEntity(ServerLevel targetWorld, Entity entity, Vec3 targetPos, float yaw, float pitch) {
        if (!isEnabled()) {
            return false;
        }

        try {
            Object result = teleportEntityMethod.invoke(null, entity, targetWorld, targetPos);
            if (!(result instanceof Entity teleported)) {
                return false;
            }

            float wrappedYaw = Mth.wrapDegrees(yaw);
            float wrappedPitch = Mth.wrapDegrees(pitch);
            teleported.setYRot(wrappedYaw);
            teleported.setXRot(wrappedPitch);
            teleported.setYHeadRot(wrappedYaw);
            if (teleported instanceof ServerPlayer player) {
                player.yHeadRotO = wrappedYaw;
                player.yRotO = wrappedYaw;
                player.xRotO = wrappedPitch;
                player.hurtMarked = true;
            }
            return true;
        } catch (Exception e) {
            Common.LOGGER.debug("Immersive Portals teleport hook failed: {}", e.getMessage());
            return false;
        }
    }

    public void upsertLinkedPortal(ServerLevel world, PortalDataManager.PortalPair pair) {
        if (!isEnabled()) {
            return;
        }

        try {
            PortalDataManager.Portal first = pair.first();
            PortalDataManager.Portal second = pair.second();
            String tag = makePortalTag(first.boundingBox(), second.boundingBox());

            Vec3 firstCenter = center(first.boundingBox());
            Vec3 secondCenter = center(second.boundingBox());

            removeNearbyTagged(world, tag, firstCenter, DEDUPE_RADIUS);
            removeNearbyTagged(world, tag, secondCenter, DEDUPE_RADIUS);

            Entity portal = createPortalEntity(world);
            if (portal == null) {
                return;
            }

            setPortalOrthodoxShapeMethod.invoke(
                    null,
                    portal,
                    guessFacing(first.boundingBox()),
                    toAabb(first.boundingBox())
            );
            invokePortalSetter(portal, secondCenter, "setDestination");
            invokePortalSetter(portal, world.dimension(), "setDestDim", "setDestinationDimension");
            portalTagField.set(portal, tag);
            world.addFreshEntity(portal);

            Object reverse = createReversePortalMethod.invoke(null, portal);
            if (reverse instanceof Entity reversePortal) {
                portalTagField.set(reversePortal, tag);
                world.addFreshEntity(reversePortal);
            }
        } catch (Exception e) {
            Common.LOGGER.debug("Immersive Portals upsert failed: {}", e.getMessage());
        }
    }

    private Entity createPortalEntity(ServerLevel world) {
        try {
            return (Entity) portalClass
                    .getConstructor(EntityType.class, Level.class)
                    .newInstance(portalEntityType, world);
        } catch (Exception e) {
            Common.LOGGER.debug("Immersive Portals portal creation failed: {}", e.getMessage());
            return null;
        }
    }

    private void invokePortalSetter(Object portal, Object arg, String... methodNames) throws Exception {
        for (String methodName : methodNames) {
            try {
                Method method = portalClass.getMethod(methodName, arg.getClass());
                method.invoke(portal, arg);
                return;
            } catch (NoSuchMethodException ignored) {
            }
        }
        throw new NoSuchMethodException("No matching portal setter");
    }

    @SuppressWarnings("unchecked")
    private void removeNearbyTagged(ServerLevel level, String tag, Vec3 center, double radius) {
        AABB box = new AABB(center, center).inflate(radius);
        level.getEntitiesOfClass((Class<Entity>) portalClass, box, entity -> matchesTag(entity, tag))
                .forEach(entity -> entity.remove(Entity.RemovalReason.KILLED));
    }

    private boolean matchesTag(Entity portalEntity, String tag) {
        try {
            Object value = portalTagField.get(portalEntity);
            return Objects.equals(value, tag);
        } catch (IllegalAccessException ignored) {
            return false;
        }
    }

    private static String makePortalTag(BoundingBox a, BoundingBox b) {
        String first = serializeBox(a);
        String second = serializeBox(b);
        return PORTAL_TAG_PREFIX + java.util.List.of(first, second).stream()
                .sorted(Comparator.naturalOrder())
                .reduce((left, right) -> left + "|" + right)
                .orElse(first);
    }

    private static String serializeBox(BoundingBox box) {
        return box.minX() + "," + box.minY() + "," + box.minZ() + "," + box.maxX() + "," + box.maxY() + "," + box.maxZ();
    }

    private static Direction guessFacing(BoundingBox box) {
        int x = box.getXSpan();
        int y = box.getYSpan();
        int z = box.getZSpan();
        if (x <= y && x <= z) {
            return Direction.EAST;
        }
        if (y <= x && y <= z) {
            return Direction.UP;
        }
        return Direction.SOUTH;
    }

    private static AABB toAabb(BoundingBox box) {
        return new AABB(
                box.minX(),
                box.minY(),
                box.minZ(),
                box.maxX() + 1.0,
                box.maxY() + 1.0,
                box.maxZ() + 1.0
        );
    }

    private static Vec3 center(BoundingBox box) {
        return new Vec3(
                (box.minX() + box.maxX() + 1.0) * 0.5,
                (box.minY() + box.maxY() + 1.0) * 0.5,
                (box.minZ() + box.maxZ() + 1.0) * 0.5
        );
    }
}
