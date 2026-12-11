package org.enthusia.tempchallenges.paper;

import org.bukkit.Material;
import org.bukkit.inventory.ItemStack;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class ChallengeSignalListenerTest {
    @Test
    void completeNetheriteSetDoesNotDependOnArmorSlots() {
        assertTrue(ChallengeSignalListener.hasCompleteNetheriteSet(List.of(
                item(Material.NETHERITE_BOOTS),
                item(Material.NETHERITE_HELMET),
                item(Material.NETHERITE_LEGGINGS),
                item(Material.NETHERITE_CHESTPLATE))));
    }

    @Test
    void incompleteNetheriteSetDoesNotClaim() {
        assertFalse(ChallengeSignalListener.hasCompleteNetheriteSet(List.of(
                item(Material.NETHERITE_HELMET),
                item(Material.NETHERITE_LEGGINGS),
                item(Material.NETHERITE_CHESTPLATE))));
    }

    // The set predicate reads only material; real ItemStack construction needs a running Paper registry.
    private static ItemStack item(Material material) {
        return new ItemStack() {
            @Override
            public Material getType() {
                return material;
            }
        };
    }
}
