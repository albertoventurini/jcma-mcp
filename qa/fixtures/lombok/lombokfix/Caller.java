package lombokfix;

/**
 * Known synthetic-member call sites over {@link Model}: a generated getter and setter (from
 * {@code @Data}) and a fluent builder chain (from {@code @Builder}). Every member call here binds
 * only because Lombok generated the member — so with Lombok running, the oracle attributes each to
 * this type ({@code lombokfix.Caller}) under the {@code MEMBERREF_SYNTHETIC} label.
 */
public class Caller {

    int getterUse() {
        Model m = Model.builder().value(3).name("x").build();
        m.setValue(5);
        return m.getValue() + m.getName().length();
    }

    /** A record accessor use — a language-mandated implicit member, not a Lombok-generated one. */
    int recUse() {
        return new Rec(1).amount();
    }
}
