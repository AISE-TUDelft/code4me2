package me.code4me.lifecycle

import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManagerListener
import me.code4me.services.agent.getParticipantAgentSetupService
import me.code4me.services.project.getProjectTokenService

/**
 * Listener for project closing events. Revokes the closing project's local
 * ACP bridge claim and marks its project activation inactive without signing
 * the application-scoped user out.
 */
class ProjectCloseListener(private val ownerProject: Project) : ProjectManagerListener {
    override fun projectClosing(project: Project) {
        if (project !== ownerProject) return
        thisLogger().info("Project closing: ${project.name}")
        getParticipantAgentSetupService().unregister(project)
        getProjectTokenService(project).setActivated(false)
    }
}
