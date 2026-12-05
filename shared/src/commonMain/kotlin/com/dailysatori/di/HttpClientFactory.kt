package com.dailysatori.di

import io.ktor.client.HttpClient

expect fun createHttpClient(followRedirects: Boolean = true): HttpClient
