package com.dailysatori.di

import com.dailysatori.data.repository.RemoteNewsSourceRepository
import com.dailysatori.service.opportunity.AiNewsOpportunityAnalyzer
import com.dailysatori.service.opportunity.DiaryThoughtOpportunityContext
import com.dailysatori.service.opportunity.NewsOpportunityCandidateSource
import com.dailysatori.service.opportunity.NewsOpportunityContext
import com.dailysatori.service.opportunity.NewsOpportunityService
import com.dailysatori.service.opportunity.NewsOpportunityStore
import com.dailysatori.service.opportunity.OpportunityAnalyzer
import com.dailysatori.service.opportunity.OpportunityCandidateSource
import org.koin.dsl.module

internal val newsOpportunityModule = module {
    single { NewsOpportunityStore(get()) }
    // Opening My Opportunities reads the local archive; only analysis needs the HTTP client.
    single<OpportunityAnalyzer> {
        val analyzer by lazy { AiNewsOpportunityAnalyzer(get(), get()) }
        OpportunityAnalyzer { analyzer.analyze(it) }
    }
    single<NewsOpportunityContext> { DiaryThoughtOpportunityContext(get(), get()) }
    single<OpportunityCandidateSource> {
        val source by lazy {
            NewsOpportunityCandidateSource(get(), get<RemoteNewsSourceRepository>()::getEnabled, get(), get(), get())
        }
        OpportunityCandidateSource { source.load() }
    }
    single { NewsOpportunityService(get(), get(), get(), get()) }
}
