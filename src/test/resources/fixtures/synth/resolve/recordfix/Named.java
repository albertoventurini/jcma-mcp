package recordfix;

/**
 * A record with a <b>reference-typed</b> component ({@code String label}) — exercises the canonical
 * constructor descriptor's FQN erasure ({@code recordfix.Named#<init>(java.lang.String)}), the one path
 * where hand-resolving a component type through the resolver-less record CU could re-crash. Its accessor
 * {@code label()} returns a reference type too, so both the accessor and the canonical ctor stay implicit.
 */
public record Named(String label) {}
