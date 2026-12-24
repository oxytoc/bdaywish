package com.birthday.app.user.service

/**
 * Email уже зарегистрирован — контроллер превращает это в ошибку поля `email` формы.
 */
class DuplicateEmailException : RuntimeException("Email уже зарегистрирован")
