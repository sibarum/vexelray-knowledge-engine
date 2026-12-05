package dev.vexelray.knowledge.acceptance;

import dev.vexelray.knowledge.api.CommitOptions;
import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.Outcome;
import dev.vexelray.knowledge.api.Row;
import dev.vexelray.knowledge.api.Txn;
import dev.vexelray.knowledge.api.TxnOptions;
import dev.vexelray.knowledge.api.entity.Ref;
import dev.vexelray.knowledge.api.query.Query;
import dev.vexelray.knowledge.api.query.QueryResult;
import dev.vexelray.knowledge.acceptance.model.Customer;
import dev.vexelray.knowledge.acceptance.model.Customer_;
import dev.vexelray.knowledge.acceptance.model.Line;
import dev.vexelray.knowledge.acceptance.model.Line_;
import dev.vexelray.knowledge.acceptance.model.ModelSchema;
import dev.vexelray.knowledge.acceptance.model.Order;
import dev.vexelray.knowledge.acceptance.model.Order_;
import dev.vexelray.knowledge.acceptance.model.Product;
import dev.vexelray.knowledge.acceptance.model.Product_;
import dev.vexelray.knowledge.acceptance.model.Region;
import dev.vexelray.knowledge.acceptance.model.Region_;
import dev.vexelray.knowledge.acceptance.model.Rep;
import dev.vexelray.knowledge.acceptance.model.Rep_;
import dev.vexelray.knowledge.acceptance.model.Vip;
import dev.vexelray.knowledge.acceptance.model.Vip_;
import dev.vexelray.knowledge.expr.IrText;
import dev.vexelray.knowledge.shard.ShardEngine;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * The entity half of the acceptance workload (slice 2 plan §1.2): generated entity types with a hierarchy (region,
 * customer, order, line), an extension, references with each delete rule and a check, written, queried with joins
 * and aggregates, deleted under each rule, and checked again after a restart, with the graph half
 * ({@link GraphWorkload}) over the same entities. Deterministic, so every check is exact.
 */
final class EntityWorkload {

    static final int REGIONS = 3;
    static final int CUSTOMERS = 4;          // per region
    static final int ORDERS = 3;             // per customer
    static final int LINES = 2;              // per order
    static final int PRODUCTS = 5;

    private EntityWorkload() {
    }

    static void commit(ShardEngine e, Consumer<Txn> body) {
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            body.accept(t);
            check(t.commit(CommitOptions.none()));
        }
    }

    static void check(Outcome o) {
        if (!o.committed()) {
            throw new IllegalStateException("did not commit: " + o);
        }
    }

    static void expect(Object want, Object got, String what) {
        if (!want.equals(got)) {
            throw new IllegalStateException(what + ": expected " + want + ", got " + got);
        }
    }

    /** Line {@code k}'s quantity and product: a fixed pattern, so the aggregates are known. */
    static int qty(int k) {
        return 1 + k % 4;
    }

    static int product(int k) {
        return k % PRODUCTS;
    }

    /** Writes the data: every region, rep, product, customer, order and line, and a VIP customer per region. */
    static void populate(ShardEngine e) {
        check(e.register(ModelSchema.INSTANCE));
        List<Ref<Product>> products = new ArrayList<>();
        commit(e, t -> {
            for (int p = 0; p < PRODUCTS; p++) {
                Ref<Product> ref = t.newRef(Product_.TYPE);
                t.put(new Product(ref, "sku-" + p, new BigDecimal(p + ".50")));
                products.add(ref);
            }
            Ref<Rep> rep = t.newRef(Rep_.TYPE);
            t.put(new Rep(rep, "rita"));
            int k = 0;
            long seq = 1_000_000;
            for (int r = 0; r < REGIONS; r++) {
                Ref<Region> region = t.newRef(Region_.TYPE);
                t.put(new Region(region, "region-" + r));
                for (int c = 0; c < CUSTOMERS; c++) {
                    Ref<Customer> customer = t.newRef(Customer_.TYPE);
                    t.put(new Customer(customer, region, "customer-" + r + "-" + c, c == 0 ? rep : null));
                    if (c == 1) {
                        t.promote(customer, new Vip("gold"));
                    }
                    for (int o = 0; o < ORDERS; o++) {
                        Ref<Order> order = t.newRef(Order_.TYPE);
                        t.put(new Order(order, customer, seq++));
                        for (int l = 0; l < LINES; l++, k++) {
                            t.put(new Line(t.newRef(Line_.TYPE), order, products.get(product(k)), qty(k)));
                        }
                    }
                }
            }
        });
        GraphWorkload.populate(e);
    }

    /** Checks the data with queries: counts, a join along each reference, the aggregates, an extension, a subtree. */
    static void verify(ShardEngine e, int regions) {
        check(e.register(ModelSchema.INSTANCE));
        int lines = regions * CUSTOMERS * ORDERS * LINES;
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            expect(lines, t.query(Query.from(Line_.TYPE)).size(), "lines");
            // A join along each line's product, and the aggregates by product.
            QueryResult perProduct = t.query(IrText.parseRel("(group (follow (scan line l) l product p inner) g "
                    + "(keys (sku p.sku)) (aggs (n count) (q sum l.qty) (low min l.qty) (avg_price avg p.price)))"));
            int[] count = new int[PRODUCTS];
            long[] sum = new long[PRODUCTS];
            for (int r = 0; r < REGIONS; r++) {
                for (int k = r * CUSTOMERS * ORDERS * LINES; k < (r + 1) * CUSTOMERS * ORDERS * LINES; k++) {
                    if (r < REGIONS - regions) {
                        continue;                        // regions deleted by the cascade come first
                    }
                    count[product(k)]++;
                    sum[product(k)] += qty(k);
                }
            }
            expect(PRODUCTS, perProduct.rows().size(), "products with lines");
            for (Row row : perProduct.rows()) {
                int p = Integer.parseInt(((String) row.get(0)).substring(4));
                expect((long) count[p], row.get(1), "lines of sku-" + p);
                expect(sum[p], row.get(2), "quantity of sku-" + p);
                expect(0, new BigDecimal(p + ".50").compareTo((BigDecimal) row.get(4)), "average price of sku-" + p);
            }
            // A hash join of orders and lines on the parent reference agrees with the hierarchy.
            QueryResult joined = t.query(IrText.parseRel("(group (join inner (scan order o) (scan line l) "
                    + "(= o.id l.order)) g (keys) (aggs (n count)))"));
            expect((long) lines, joined.rows().getFirst().get(0), "order-line pairs");
            expect(regions, t.query(Query.from(Customer_.TYPE).with(Vip_.TYPE)).size(), "VIP customers");
            Region first = t.query(Query.from(Region_.TYPE).orderBy(Region_.name.desc()).limit(1)).list().getFirst();
            expect(CUSTOMERS * ORDERS, t.query(Query.from(Order_.TYPE).under(first.id())).size(), "orders in a region");
            expect(CUSTOMERS * ORDERS * LINES, t.query(Query.from(Line_.TYPE).under(first.id())).size(),
                    "lines in a region");
            // Every reference resolves: the products fetched with the lines, the orders by ID.
            var withProducts = t.query(Query.from(Line_.TYPE).fetch(Line_.product));
            for (Line l : withProducts) {
                if (withProducts.resolve(l.product()) == null || t.get(l.order()).isEmpty()) {
                    throw new IllegalStateException("a dangling reference from " + l);
                }
            }
        }
        GraphWorkload.verify(e, regions);
    }

    /**
     * Deletes under each rule: a rep (SET_NULL clears the customers' references), a product (RESTRICT: refused while
     * lines refer to it), a region (CASCADE: its customers, their VIP extensions, orders and lines go too).
     */
    static void deletes(ShardEngine e) {
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            Rep rep = t.query(Query.from(Rep_.TYPE)).list().getFirst();
            t.delete(rep.id());
            check(t.commit(CommitOptions.none()));
        }
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            expect(0, t.query(Query.from(Customer_.TYPE).where(Customer_.rep.isNotNull())).size(), "customers with reps");
        }
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            t.delete(t.query(Query.from(Product_.TYPE).where(Product_.sku.eq("sku-0"))).list().getFirst().id());
            Outcome o = t.commit(CommitOptions.none());
            if (!(o instanceof Outcome.ConstraintViolated)) {
                throw new IllegalStateException("deleting a product with lines: " + o);
            }
        }
        commit(e, t -> t.delete(t.query(Query.from(Region_.TYPE).orderBy(Region_.name.asc()).limit(1)).list()
                .getFirst().id()));
    }

    /** The whole entity run: populate, verify, restart, verify, delete, restart, verify. */
    static void run(java.nio.file.Path dir) throws java.io.IOException {
        try (ShardEngine e = ShardEngine.open(dir, Workload.SETTINGS, new dev.vexelray.knowledge.testkit.LocalDriver())) {
            populate(e);
            verify(e, REGIONS);
        }
        try (ShardEngine e = ShardEngine.open(dir, Workload.SETTINGS, new dev.vexelray.knowledge.testkit.LocalDriver())) {
            verify(e, REGIONS);
            deletes(e);
            verify(e, REGIONS - 1);
        }
        try (ShardEngine e = ShardEngine.open(dir, Workload.SETTINGS, new dev.vexelray.knowledge.testkit.LocalDriver())) {
            verify(e, REGIONS - 1);
        }
    }

    // ---- the kill test's entities ----

    /** The customer and product a killed writer's orders belong to, made once. */
    static Ref<Customer>[] ensure(ShardEngine e, Ref<Product>[] product) {
        check(e.register(ModelSchema.INSTANCE));
        @SuppressWarnings("unchecked") Ref<Customer>[] customer = new Ref[1];
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            List<Customer> cs = t.query(Query.from(Customer_.TYPE)).list();
            if (!cs.isEmpty()) {
                customer[0] = cs.getFirst().id();
                product[0] = t.query(Query.from(Product_.TYPE).where(Product_.sku.eq("widget"))).list().getFirst().id();
                return customer;
            }
        }
        commit(e, t -> {
            Ref<Region> region = t.newRef(Region_.TYPE);
            t.put(new Region(region, "kill"));
            customer[0] = t.newRef(Customer_.TYPE);
            t.put(new Customer(customer[0], region, "writer", null));
            product[0] = t.newRef(Product_.TYPE);
            t.put(new Product(product[0], "widget", BigDecimal.ONE));
        });
        return customer;
    }

    /** In a killed writer's batch: one order numbered {@code seq}, with {@code lines} lines. */
    static void order(Txn t, Ref<Customer> customer, Ref<Product> product, long seq, int lines) {
        Ref<Order> order = t.newRef(Order_.TYPE);
        t.put(new Order(order, customer, seq));
        for (int l = 0; l < lines; l++) {
            t.put(new Line(t.newRef(Line_.TYPE), order, product, 1 + l));
        }
        GraphWorkload.bought(t, customer, product, seq);
    }

    /** What a killed writer left: one order per whole batch, each with all its lines, every reference resolving. */
    static void verifyKilled(ShardEngine e, long batches, int lines) {
        if (batches == 0) {
            return;
        }
        check(e.register(ModelSchema.INSTANCE));
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            QueryResult perOrder = t.query(IrText.parseRel("(group (follow (scan line l) l product p inner) g "
                    + "(keys (o l.order)) (aggs (n count) (q sum l.qty)))"));
            expect(batches, (long) perOrder.rows().size(), "orders with lines");
            for (Row r : perOrder.rows()) {
                expect((long) lines, r.get(1), "lines of order " + r.get(0));
                expect((long) lines * (lines + 1) / 2, r.get(2), "quantity of order " + r.get(0));
                if (t.get(Ref.<Order>of((Id) r.get(0))).isEmpty()) {
                    throw new IllegalStateException("lines of a missing order " + r.get(0));
                }
            }
            List<Long> seqs = t.query(Query.from(Order_.TYPE).orderBy(Order_.seq.asc())).list().stream()
                    .map(Order::seq).toList();
            for (int i = 0; i < seqs.size(); i++) {
                expect((long) i * Workload.BATCH, seqs.get(i), "order " + i + "'s number");
            }
        }
        GraphWorkload.verifyKilled(e, batches);
    }
}
