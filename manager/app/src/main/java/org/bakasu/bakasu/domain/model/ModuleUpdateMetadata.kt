package org.bakasu.bakasu.domain.model

import org.bakasu.bakasu.data.module.actions.ActionsArtifact

data class ModuleUpdateMetadata(
    val zipUrl: String,
    val version: String,
    val changelog: String,
    val versionCode: Int = 0,
    val actionsArtifact: ActionsArtifact? = null,
)
