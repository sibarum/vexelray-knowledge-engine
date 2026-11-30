package dev.vexelray.knowledge.acceptance.model;

import dev.vexelray.knowledge.api.DeleteRule;
import dev.vexelray.knowledge.api.entity.*;

/** A sales rep, whom customers refer to; deleting one sets their reference to null. */
@Entity
public record Rep(@Id Ref<Rep> id, String name) {
}
