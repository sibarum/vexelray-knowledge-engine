package dev.vexelray.knowledge.acceptance;

import dev.vexelray.knowledge.api.Txn;
import dev.vexelray.knowledge.api.TxnOptions;
import dev.vexelray.knowledge.api.entity.Ref;
import dev.vexelray.knowledge.api.query.Query;
import dev.vexelray.knowledge.api.query.QueryResult;
import dev.vexelray.knowledge.api.query.Rel;
import dev.vexelray.knowledge.acceptance.model.Bought;
import dev.vexelray.knowledge.acceptance.model.Bought_;
import dev.vexelray.knowledge.acceptance.model.Customer;
import dev.vexelray.knowledge.acceptance.model.Customer_;
import dev.vexelray.knowledge.acceptance.model.Market_;
import dev.vexelray.knowledge.acceptance.model.Product;
import dev.vexelray.knowledge.acceptance.model.Product_;
import dev.vexelray.knowledge.acceptance.model.Referred;
import dev.vexelray.knowledge.acceptance.model.Referred_;
import dev.vexelray.knowledge.expr.IrText;
import dev.vexelray.knowledge.shard.ShardEngine;

import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import static dev.vexelray.knowledge.acceptance.EntityWorkload.CUSTOMERS;
import static dev.vexelray.knowledge.acceptance.EntityWorkload.PRODUCTS;
import static dev.vexelray.knowledge.acceptance.EntityWorkload.REGIONS;
import static dev.vexelray.knowledge.acceptance.EntityWorkload.commit;
import static dev.vexelray.knowledge.acceptance.EntityWorkload.expect;

/**
 * The graph half of the acceptance workload (slice 3 plan §1.2): the {@code market} graph over the entity workload's
 * customers, products and reps, with a co-located edge type ({@code bought}, under its customer), one that is not
 * ({@code referred}, customer to customer) and a reference ({@code served_by}); traversed by hops and reach in each
 * direction, typed and in the IR form, before and after a restart and after the entity workload's deletes cascade
 * through the edges. Deterministic, so every check is exact.
 *
 * <p>Customer {@code i} (numbered across regions in name order) bought products {@code i % 5} and {@code (i + 2) % 5},
 * {@code 1 + i % CUSTOMERS} times each, and referred customer {@code i + 1}: one chain through every region.
 */
final class GraphWorkload {

    private GraphWorkload() {
    }

    static List<Ref<Customer>> customers(Txn t) {
        return t.query(Query.from(Customer_.TYPE).orderBy(Customer_.name.asc())).list().stream()
                .map(Customer::id).toList();
    }

    static List<Ref<Product>> products(Txn t) {
        return t.query(Query.from(Product_.TYPE).orderBy(Product_.sku.asc())).list().stream()
                .map(Product::id).toList();
    }

    /** Writes the edges, after {@link EntityWorkload#populate}. */
    static void populate(ShardEngine e) {
        commit(e, t -> {
            List<Ref<Customer>> cs = customers(t);
            List<Ref<Product>> ps = products(t);
            for (int i = 0; i < cs.size(); i++) {
                int times = 1 + i % CUSTOMERS;
                t.put(new Bought(t.newRef(Bought_.TYPE), cs.get(i), ps.get(i % PRODUCTS), times));
                t.put(new Bought(t.newRef(Bought_.TYPE), cs.get(i), ps.get((i + 2) % PRODUCTS), times));
                if (i + 1 < cs.size()) {
                    t.put(new Referred(t.newRef(Referred_.TYPE), cs.get(i), cs.get(i + 1)));
                }
            }
        });
    }

    /** Customer {@code i}'s name. */
    static String name(int i) {
        return "customer-" + i / CUSTOMERS + "-" + i % CUSTOMERS;
    }

    /** Checks the graph when the last {@code regions} regions are left, the first deleted with their edges. */
    static void verify(ShardEngine e, int regions) {
        int lo = (REGIONS - regions) * CUSTOMERS;
        int hi = REGIONS * CUSTOMERS;                        // customers lo to hi - 1 are left
        int n = hi - lo;
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            // Hops out along the co-located edge: one per edge, and each product once.
            expect(2 * n, t.query(Query.from(Customer_.TYPE).hop(Market_.bought)).size(), "purchases");
            Set<Integer> bought = new TreeSet<>();
            int buyersOf0 = 0;
            for (int i = lo; i < hi; i++) {
                bought.add(i % PRODUCTS);
                bought.add((i + 2) % PRODUCTS);
                buyersOf0 += i % PRODUCTS == 0 || (i + 2) % PRODUCTS == 0 ? 1 : 0;
            }
            expect(bought.size(), t.query(Query.from(Customer_.TYPE).hop(Market_.bought).distinct()).size(),
                    "products bought");
            // In along it: who bought sku-0, read through the target's reverse index.
            expect(buyersOf0, t.query(Query.from(Product_.TYPE).where(Product_.sku.eq("sku-0"))
                    .hopIn(Market_.bought)).size(), "buyers of sku-0");
            // The edge bound, in the IR form: the purchases' total.
            QueryResult total = t.query(IrText.parseRel("(group (expand (scan customer c) c market (bought) out b p "
                    + "inner) g (keys) (aggs (k count) (times sum b.times)))"));
            expect((long) 2 * n, total.rows().getFirst().get(0), "purchases, in the IR form");
            expect((long) regions * 2 * CUSTOMERS * (CUSTOMERS + 1) / 2, total.rows().getFirst().get(1),
                    "times bought");
            String plan = t.explain(IrText.parseRel("(expand (scan customer c) c market (bought) out - p inner)"))
                    .toString();
            if (!plan.contains("by subtree")) {
                throw new IllegalStateException("a co-located edge's out-edges not read as a subtree:\n" + plan);
            }
            // Reach along the referrals, out from the chain's first and in from its last; each node once.
            expect(n - 1, t.query(Query.from(Customer_.TYPE).where(Customer_.name.eq(name(lo)))
                    .reach(Market_.referred, Rel.Direction.OUT, 1, Rel.MAX_REACH)).size(), "referred onward");
            expect(2, t.query(Query.from(Customer_.TYPE).where(Customer_.name.eq(name(lo)))
                    .reach(Market_.referred, Rel.Direction.OUT, 2, 3)).size(), "referred at depths 2 and 3");
            expect(n - 1, t.query(Query.from(Customer_.TYPE).where(Customer_.name.eq(name(hi - 1)))
                    .reach(Market_.referred, Rel.Direction.IN, 1, Rel.MAX_REACH)).size(), "referred back");
            expect(n, t.query(Query.from(Customer_.TYPE).where(Customer_.name.eq(name(lo + n / 2)))
                    .reach(Market_.referred, Rel.Direction.BOTH, 0, Rel.MAX_REACH)).size(), "the whole chain");
            QueryResult deepest = t.query(IrText.parseRel("(group (reach (filter (scan customer c) (= c.name \""
                    + name(lo) + "\")) c market (referred) out 1 64 m d) g (keys) (aggs (k count) (deepest max d.depth)))"));
            expect((long) n - 1, deepest.rows().getFirst().get(0), "reached, in the IR form");
            expect(n - 1, deepest.rows().getFirst().get(1), "the deepest");
            // A reference as a label: the rep serving customers, until the rep is deleted and the references cleared.
            expect(regions == REGIONS ? REGIONS : 0, t.query(Query.from(Customer_.TYPE).hop(Market_.served_by)).size(),
                    "customers served");
            // Every edge's ends are there.
            for (Bought b : t.query(Query.from(Bought_.TYPE))) {
                if (t.get(b.customer()).isEmpty() || t.get(b.product()).isEmpty()) {
                    throw new IllegalStateException("an edge to a missing node: " + b);
                }
            }
            for (Referred r : t.query(Query.from(Referred_.TYPE))) {
                if (t.get(r.by()).isEmpty() || t.get(r.who()).isEmpty()) {
                    throw new IllegalStateException("an edge to a missing node: " + r);
                }
            }
            expect(n - 1, t.query(Query.from(Referred_.TYPE)).size(), "referrals");
        }
    }

    // ---- the kill test's edges ----

    /** In a killed writer's batch: the writer customer bought the product, {@code seq} times. */
    static void bought(Txn t, Ref<Customer> customer, Ref<Product> product, long seq) {
        t.put(new Bought(t.newRef(Bought_.TYPE), customer, product, (int) seq));
    }

    /** What a killed writer left: one purchase per whole batch, numbered as its order is, found by a hop. */
    static void verifyKilled(ShardEngine e, long batches) {
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            List<Product> products = t.query(Query.from(Customer_.TYPE).where(Customer_.name.eq("writer"))
                    .hop(Market_.bought)).list();
            expect(batches, (long) products.size(), "the writer's purchases");
            List<Bought> purchases = t.query(Query.from(Bought_.TYPE).orderBy(Bought_.times.asc())).list();
            expect(batches, (long) purchases.size(), "purchases");
            for (int i = 0; i < purchases.size(); i++) {
                expect((int) (i * Workload.BATCH), purchases.get(i).times(), "purchase " + i + "'s number");
            }
        }
    }
}
