package dev.vexelray.knowledge.acceptance.model;

import dev.vexelray.knowledge.api.DeleteRule;
import dev.vexelray.knowledge.api.entity.*;

/** A root of the hierarchy: region, customer, order, line. */
@Entity
public record Region(@Id Ref<Region> id, String name) {
}
