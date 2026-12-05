package io.github.ohyusu.longo.durable.material;

/** Closed first-party prepared effects. Structural validity never grants approval or dispatch. @hidden */
public sealed interface PreparedOperation extends Material
        permits PreparedCall, PreparedWorkspaceMutation, PreparedWorkspaceCommand, PreparedBusinessOperation {
    PreparedOperationSource source();
    String kind();
    String effectKind();
    String recoveryKind();
}
