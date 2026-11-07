package com.cnsharp.yolo.panel

/** One entry in the agents dropdown. */
internal data class AgentRow(
    val id: String,
    val displayName: String,
    val command: String,
    val baseArgs: String,
    val skipFlag: String,
    val resumeFlag: String,
    val iconPath: String
)
