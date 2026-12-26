package net.jasperfx.critterstack.spring.boot;

/**
 * The application's configuration cannot work with the store, found while the application starts. Boot prints it as a
 * failure analysis: what is wrong, and what to change.
 */
public class CritterStackConfigurationException extends IllegalStateException {
    private final String description;
    private final String action;

    CritterStackConfigurationException(String description, String action) {
        super(description + " " + action);
        this.description = description;
        this.action = action;
    }

    /** What is wrong. */
    public String getDescription() { return description; }

    /** What to change. */
    public String getAction() { return action; }
}
