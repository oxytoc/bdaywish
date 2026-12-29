package com.birthday.app.tenant.dto

/**
 * Данные страницы настроек команды: предзаполненная [form] + invite-код команды.
 * View-DTO — JPA-сущность Workspace (с реквизитами и invite-кодом) в модель шаблона
 * не кладётся: наружу идут только поля формы и код приглашения.
 */
data class WorkspaceSettingsData(
    val form: WorkspaceSettingsForm,
    val inviteCode: String,
)
