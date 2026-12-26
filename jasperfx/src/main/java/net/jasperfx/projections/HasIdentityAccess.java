package net.jasperfx.projections;

/** A projection that can say how the events of one of its identities are found. */
public interface HasIdentityAccess {
    IdentityAccess identityAccess();
}
