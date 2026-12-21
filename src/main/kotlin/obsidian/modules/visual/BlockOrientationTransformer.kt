package obsidian.modules.visual

import org.bukkit.Axis
import org.bukkit.block.BlockFace
import org.bukkit.block.data.*
import org.bukkit.block.data.type.Door
import org.bukkit.block.data.type.Stairs

/**
 * Pure block-orientation mirroring and rotation transformer used by [MirrorService]
 * so stairs, doors, trapdoors, logs, dispensers, rails, and multi-face blocks align symmetrically.
 */
object BlockOrientationTransformer {

    /**
     * Transforms a [BlockFace] according to a mirror axis or clockwise 90-degree step count.
     */
    fun mirrorFace(face: BlockFace, flipX: Boolean, flipZ: Boolean): BlockFace = when (face) {
        BlockFace.EAST -> if (flipX) BlockFace.WEST else face
        BlockFace.WEST -> if (flipX) BlockFace.EAST else face
        BlockFace.NORTH -> if (flipZ) BlockFace.SOUTH else face
        BlockFace.SOUTH -> if (flipZ) BlockFace.NORTH else face
        BlockFace.NORTH_EAST -> composeDiagonal(flipX, flipZ, east = true, north = true)
        BlockFace.NORTH_WEST -> composeDiagonal(flipX, flipZ, east = false, north = true)
        BlockFace.SOUTH_EAST -> composeDiagonal(flipX, flipZ, east = true, north = false)
        BlockFace.SOUTH_WEST -> composeDiagonal(flipX, flipZ, east = false, north = false)
        else -> face
    }

    /**
     * Rotates a horizontal [BlockFace] clockwise by [steps] * 90 degrees.
     */
    fun rotateFaceCW(face: BlockFace, steps: Int): BlockFace {
        val norm = ((steps % 4) + 4) % 4
        if (norm == 0) return face
        var current = face
        repeat(norm) {
            current = when (current) {
                BlockFace.NORTH -> BlockFace.EAST
                BlockFace.EAST -> BlockFace.SOUTH
                BlockFace.SOUTH -> BlockFace.WEST
                BlockFace.WEST -> BlockFace.NORTH
                BlockFace.NORTH_EAST -> BlockFace.SOUTH_EAST
                BlockFace.SOUTH_EAST -> BlockFace.SOUTH_WEST
                BlockFace.SOUTH_WEST -> BlockFace.NORTH_WEST
                BlockFace.NORTH_WEST -> BlockFace.NORTH_EAST
                else -> current
            }
        }
        return current
    }

    /**
     * Rotates a block [Axis] by [steps] * 90 degrees around the vertical Y axis.
     */
    fun rotateAxisCW(axis: Axis, steps: Int): Axis {
        val odd = (((steps % 4) + 4) % 4) % 2 == 1
        if (!odd) return axis
        return when (axis) {
            Axis.X -> Axis.Z
            Axis.Z -> Axis.X
            Axis.Y -> Axis.Y
        }
    }

    /**
     * Mirrors a [Rail.Shape] across X and/or Z axes.
     */
    fun mirrorRailShape(shape: Rail.Shape, flipX: Boolean, flipZ: Boolean): Rail.Shape {
        var result = shape
        if (flipX) {
            result = when (result) {
                Rail.Shape.ASCENDING_EAST -> Rail.Shape.ASCENDING_WEST
                Rail.Shape.ASCENDING_WEST -> Rail.Shape.ASCENDING_EAST
                Rail.Shape.NORTH_EAST -> Rail.Shape.NORTH_WEST
                Rail.Shape.NORTH_WEST -> Rail.Shape.NORTH_EAST
                Rail.Shape.SOUTH_EAST -> Rail.Shape.SOUTH_WEST
                Rail.Shape.SOUTH_WEST -> Rail.Shape.SOUTH_EAST
                else -> result
            }
        }
        if (flipZ) {
            result = when (result) {
                Rail.Shape.ASCENDING_NORTH -> Rail.Shape.ASCENDING_SOUTH
                Rail.Shape.ASCENDING_SOUTH -> Rail.Shape.ASCENDING_NORTH
                Rail.Shape.NORTH_EAST -> Rail.Shape.SOUTH_EAST
                Rail.Shape.SOUTH_EAST -> Rail.Shape.NORTH_EAST
                Rail.Shape.NORTH_WEST -> Rail.Shape.SOUTH_WEST
                Rail.Shape.SOUTH_WEST -> Rail.Shape.NORTH_WEST
                else -> result
            }
        }
        return result
    }

    /**
     * Rotates a [Rail.Shape] clockwise by [steps] * 90 degrees.
     */
    fun rotateRailShapeCW(shape: Rail.Shape, steps: Int): Rail.Shape {
        val norm = ((steps % 4) + 4) % 4
        if (norm == 0) return shape
        var result = shape
        repeat(norm) {
            result = when (result) {
                Rail.Shape.NORTH_SOUTH -> Rail.Shape.EAST_WEST
                Rail.Shape.EAST_WEST -> Rail.Shape.NORTH_SOUTH
                Rail.Shape.ASCENDING_NORTH -> Rail.Shape.ASCENDING_EAST
                Rail.Shape.ASCENDING_EAST -> Rail.Shape.ASCENDING_SOUTH
                Rail.Shape.ASCENDING_SOUTH -> Rail.Shape.ASCENDING_WEST
                Rail.Shape.ASCENDING_WEST -> Rail.Shape.ASCENDING_NORTH
                Rail.Shape.NORTH_EAST -> Rail.Shape.SOUTH_EAST
                Rail.Shape.SOUTH_EAST -> Rail.Shape.SOUTH_WEST
                Rail.Shape.SOUTH_WEST -> Rail.Shape.NORTH_WEST
                Rail.Shape.NORTH_WEST -> Rail.Shape.NORTH_EAST
            }
        }
        return result
    }

    /**
     * Flips a stair corner [Stairs.Shape] left/right for odd-axis reflections.
     */
    fun mirrorStairShape(shape: Stairs.Shape, flipX: Boolean, flipZ: Boolean): Stairs.Shape {
        if (!(flipX xor flipZ)) return shape
        return when (shape) {
            Stairs.Shape.INNER_LEFT -> Stairs.Shape.INNER_RIGHT
            Stairs.Shape.INNER_RIGHT -> Stairs.Shape.INNER_LEFT
            Stairs.Shape.OUTER_LEFT -> Stairs.Shape.OUTER_RIGHT
            Stairs.Shape.OUTER_RIGHT -> Stairs.Shape.OUTER_LEFT
            Stairs.Shape.STRAIGHT -> Stairs.Shape.STRAIGHT
        }
    }

    /**
     * Flips a door hinge side for odd-axis reflections.
     */
    fun mirrorDoorHinge(hinge: Door.Hinge, flipX: Boolean, flipZ: Boolean): Door.Hinge {
        if (!(flipX xor flipZ)) return hinge
        return if (hinge == Door.Hinge.LEFT) Door.Hinge.RIGHT else Door.Hinge.LEFT
    }

    /**
     * Applies mirror reflection ([flipX], [flipZ]) to a cloned [BlockData].
     */
    fun applyMirror(source: BlockData, flipX: Boolean, flipZ: Boolean): BlockData {
        val data = source.clone()
        if (!flipX && !flipZ) return data

        if (data is Directional) {
            val next = mirrorFace(data.facing, flipX, flipZ)
            if (next != data.facing && next in data.faces) {
                data.facing = next
            }
        }
        if (data is Stairs) {
            data.shape = mirrorStairShape(data.shape, flipX, flipZ)
        }
        if (data is Door) {
            data.hinge = mirrorDoorHinge(data.hinge, flipX, flipZ)
        }
        if (data is Rail) {
            data.shape = mirrorRailShape(data.shape, flipX, flipZ)
        }
        if (data is MultipleFacing) {
            val enabled = data.allowedFaces.filter { data.hasFace(it) }
            val mapped = enabled.map { mirrorFace(it, flipX, flipZ) }.toSet()
            for (face in data.allowedFaces) {
                data.setFace(face, face in mapped)
            }
        }
        return data
    }

    /**
     * Applies clockwise rotation ([steps] * 90°) to a cloned [BlockData].
     */
    fun applyRotationCW(source: BlockData, steps: Int): BlockData {
        val norm = ((steps % 4) + 4) % 4
        val data = source.clone()
        if (norm == 0) return data

        if (data is Directional) {
            val next = rotateFaceCW(data.facing, norm)
            if (next != data.facing && next in data.faces) {
                data.facing = next
            }
        }
        if (data is Orientable) {
            val nextAxis = rotateAxisCW(data.axis, norm)
            if (nextAxis in data.axes) {
                data.axis = nextAxis
            }
        }
        if (data is Rail) {
            data.shape = rotateRailShapeCW(data.shape, norm)
        }
        if (data is MultipleFacing) {
            val enabled = data.allowedFaces.filter { data.hasFace(it) }
            val mapped = enabled.map { rotateFaceCW(it, norm) }.toSet()
            for (face in data.allowedFaces) {
                data.setFace(face, face in mapped)
            }
        }
        return data
    }

    private fun composeDiagonal(flipX: Boolean, flipZ: Boolean, east: Boolean, north: Boolean): BlockFace {
        val e = if (flipX) !east else east
        val n = if (flipZ) !north else north
        return when {
            n && e -> BlockFace.NORTH_EAST
            n && !e -> BlockFace.NORTH_WEST
            !n && e -> BlockFace.SOUTH_EAST
            else -> BlockFace.SOUTH_WEST
        }
    }
}
