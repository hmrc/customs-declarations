/*
 * Copyright 2024 HM Revenue & Customs
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package uk.gov.hmrc.customs.declaration.config

import com.google.inject.AbstractModule
import uk.gov.hmrc.customs.declaration.services.{CallbackSender, DeclarationsConfigService, FileTransmissionNotificationSender, TransmissionRequestProcessingJob}
import uk.gov.hmrc.customs.declaration.services.queue.{MongoBackedWorkItemService, QueueJob, WorkItemProcessingScheduler, WorkItemService}

import java.time.Clock

class CustomsDeclarationsModule extends AbstractModule {
  override def configure(): Unit = {
    // asEagerSingleton forces evaluation at application startup time
    bind(classOf[DeclarationsConfigService]).asEagerSingleton()
    bind(classOf[ServiceConfiguration]).to(classOf[PlayBasedServiceConfiguration])
    bind(classOf[Clock]).toInstance(Clock.systemUTC())
    bind(classOf[CallbackSender]).to(classOf[FileTransmissionNotificationSender])
    bind(classOf[QueueJob]).to(classOf[TransmissionRequestProcessingJob])
    bind(classOf[WorkItemService]).to(classOf[MongoBackedWorkItemService])
    bind(classOf[WorkItemProcessingScheduler]).asEagerSingleton()
  }
}
