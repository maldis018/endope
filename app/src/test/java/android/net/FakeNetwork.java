package android.net;

/**
 * A stand-in for android.net.Network in JVM tests. The class is in android.net because the Network constructor is
 * package-private, and it overrides equals and hashCode because the android.jar versions throw on the JVM.
 */
public final class FakeNetwork extends Network {
    private final int id;

    public FakeNetwork(int id) {
        super();
        this.id = id;
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof FakeNetwork && ((FakeNetwork) other).id == id;
    }

    @Override
    public int hashCode() {
        return id;
    }

    @Override
    public String toString() {
        return "FakeNetwork(" + id + ")";
    }
}
