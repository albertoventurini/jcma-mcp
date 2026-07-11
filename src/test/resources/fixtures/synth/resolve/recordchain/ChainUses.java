package recordchain;

public class ChainUses {
    double useChained(Business business) {
        return business.coordinates().get().latitude(); // Optional<Coordinates>.get() -> Coordinates
    }

    String useVar(Holder h) {
        var first = h.events().getFirst();              // List<Event>.getFirst() -> Event
        return first.displayName();
    }
}
