package com.creatorcontenthub.domain.exception

class JobCurrentlyProcessingException(jobId: String) :
    IllegalStateException("Job $jobId is currently processing")
