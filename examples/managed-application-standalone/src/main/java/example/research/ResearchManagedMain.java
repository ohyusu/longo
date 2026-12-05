package example.research;

import io.github.ohyusu.longo.service.application.ManagedApplications;

/** Explicitly trusted application entrypoint. No factory class is taken from configuration. */
public final class ResearchManagedMain {
    private ResearchManagedMain() { }
    public static void main(String[] arguments) {
        ManagedApplications.run(arguments, new ResearchManagedFactory());
    }
}
