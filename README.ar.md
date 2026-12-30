<div dir="rtl">

# أداة اختبار عزل الجلسات في تطبيقات أندرويد

[English](README.md)

أداة Kotlin تجيب عن سؤال واحد: **هل يمكن أن يحلّ رد قديم محلّ بيانات المستخدم الحالي بعد تسجيل الخروج؟**

يطلب المستخدم الأول تحديث بياناته على شبكة بطيئة، ثم يسجّل خروجه، ويدخل مستخدم آخر من الجهاز نفسه. بعدها يصل رد الأول. كثير من التطبيقات لا يسأل: لمن هذا الرد؟

| قبل الإصلاح | بعد الإصلاح |
|---|---|
| ![دخل المستخدم الثاني وظهر ملف الأول](docs/images/demo-vulnerable.png) | ![دخل المستخدم الثاني وظهر ملفه هو](docs/images/demo-fixed.png) |

الصورتان من اختبار الواجهة في هذا المستودع، بعد الخطوات نفسها على محاكي أندرويد 14.

## جرّبها

**على الهاتف:** ثبّت <code dir="ltr">session-demo.apk</code> من [صفحة آخر إصدار](https://github.com/AhmedSec8/android-session-isolation/releases/latest) واتبع الخطوات الأربع الظاهرة على الشاشة. يعمل التطبيق دون إنترنت، بالعربية والإنجليزية حسب لغة الهاتف.

**في المتصفح:** تقريران جاهزان يُفتحان مباشرة، [قبل الإصلاح](https://ahmedsec8.github.io/reports/android-before.html#ar) و[بعده](https://ahmedsec8.github.io/reports/android-after.html#ar).

**على الحاسوب،** مع Java 17 أو أحدث:

</div>

```sh
git clone https://github.com/AhmedSec8/android-session-isolation.git
cd android-session-isolation
./gradlew clientReport
```

<div dir="rtl">

يشغّل هذا الأمر الاختبارات على التطبيق التجريبي، ثم يطبع مكان التقرير. على ويندوز اكتب <code dir="ltr">gradlew</code> بدل <code dir="ltr">./gradlew</code>.

## استخدمها في تطبيقك

**1. أضف الأداة.** أضف JitPack إلى المستودعات في <code dir="ltr">settings.gradle.kts</code>:

</div>

```kotlin
maven("https://jitpack.io") {
    content { includeGroup("com.github.AhmedSec8.android-session-isolation") }
}
```

<div dir="rtl">

ثم أضف هذا السطر في الوحدة التي فيها الـ ViewModel:

</div>

```kotlin
testImplementation("com.github.AhmedSec8.android-session-isolation:session-isolation-client-report:v0.7.0")
```

<div dir="rtl">

**2. اربط الـ ViewModel.** لا يتغير شيء في التطبيق. صنف صغير داخل الاختبار يعطي الـ ViewModel مصدر بيانات وهميًا، وينسخ ما يعرضه، ويمرّر إليه ثلاثة أوامر:

</div>

```kotlin
class InboxSubject(environment: TestEnvironment<Inbox>) : SessionSubject<Inbox> {
    private val model = InboxViewModel(api = { token -> environment.backend.respond(token) })
    private val shown = environment.stateFlow(Inbox(), Inbox::loading, { it.error != null }) { "${it.user} ${it.message} ${it.error}" }

    init {
        environment.follow(model.viewModelScope)
        environment.scope.launch { model.state.collect { shown.value = it } }
    }

    override fun signIn(login: SyntheticLogin) = model.signIn(login.user, login.token)
    override fun signOut() = model.signOut()
    override fun requestData() = model.refresh()
    override fun exposedState() = model.state.value
}
```

<div dir="rtl">

إذا كان تطبيقك يزيل الشاشة عند الخروج، فأنشئ ViewModel جديدًا في <code dir="ltr">signIn()</code>، وأزل القديم في <code dir="ltr">signOut()</code> كما يفعل التطبيق: [مثال](demo-app/src/test/kotlin/com/ahmedsec8/sessiondemo/app/UnchangedViewModelTest.kt).

**3. اختبره.**

</div>

```kotlin
@Test
fun inboxIsIsolated() = assertSessionIsolated { InboxSubject(it) }
```

<div dir="rtl">

هذا اختبار وحدة عادي يستغرق نحو ثانية. إذا تسرّب شيء، تذكر الرسالة في أي سيناريو حدث ذلك، وتعرض محتوى الحالة.

إذا كان تطبيقك يغيّر الجلسة أو الحالة من خارج الخيط الرئيسي أيضًا، فاكتب <code dir="ltr">assertSessionIsolated(severalThreads = true)</code>. عندها تعمل ثلاثة سيناريوهات إضافية. وإذا كان يحمي نفسه بإلغاء طلباته عند الخروج، ومكتبة الشبكة فيه تُسقط الطلب الملغى كما تفعل Retrofit وKtor، فأضف <code dir="ltr">delivery = DeliveryMode.HONOURS_CANCELLATION</code>. وإذا كان يعرض الأخطاء في رسالة عابرة (snackbar) لا تظهر في هذه الحالة، فأضف <code dir="ltr">accepted = setOf(EvidenceGap.ERROR_NOT_OBSERVED)</code>. المثال الكامل في [<code dir="ltr">OrdinaryViewModelTest</code>](demo-app/src/test/kotlin/com/ahmedsec8/sessiondemo/app/OrdinaryViewModelTest.kt).

## على تطبيق كتبه شخص آخر

[Lissen](https://github.com/GrakovNe/lissen-android) مشغّل كتب صوتية مفتوح المصدر، فيه تسجيل دخول وخروج. تنجح شاشة المكتبة فيه، كما هي، في 11 سيناريو من 11. ولو أبقى التطبيق هذه الشاشة بعد خروج المستخدم لنجح منها 2 فقط. [ما الذي فُحص وكيف تعيد التجربة](examples/lissen/README.ar.md).

## تقرير العميل

</div>

```kotlin
@Test
fun reportForTheClient() {
    writeClientReport(project = "Shop", version = "1.4.0") { InboxSubject(it) }
}
```

<div dir="rtl">

يكتب هذا ملفًا واحدًا هو <code dir="ltr">build/client-reports/&lt;run&gt;/report.html</code>. يبدأ التقرير بالجواب، ويمكن إرساله وحده أو طباعته. تُحجب فيه عناوين البريد ورموز الدخول (tokens) وكلمات المرور بأشكالها المعتادة. ومع ذلك راجعه قبل إرساله، فالأداة لا تعرف كل نص خاص. فيه العربية والإنجليزية، ويختار القارئ اللغة من أعلى الصفحة. إذا طلب العميل لغة واحدة فأضف <code dir="ltr">language = "ar"</code> أو <code dir="ltr">language = "en"</code>.

| بالعربية | بالإنجليزية |
|---|---|
| ![تقرير العميل بالعربية](docs/images/client-report-ar.png) | ![تقرير العميل بالإنجليزية](docs/images/client-report-en.png) |

يفصل التقرير بين جوابين: ما كان في ذاكرة التطبيق، وما ظهر فعلًا على الشاشة. وبعد الإصلاح، مرّر ملف <code dir="ltr">results.json</code> السابق في <code dir="ltr">retestOf</code> لتظهر المقارنة بين الفحصين.

## الخلل والإصلاح

هذا الكود يمسح الحالة عند الخروج ويكتب كتابة ذرّية، ومع ذلك تتسرّب البيانات:

</div>

```kotlin
val profile = api.loadProfile(token)
state.update { it.copy(profile = profile) }
```

<div dir="rtl">

الإصلاح يعطي كل دخول وكل خروج رقمًا جديدًا، ويحفظ الرقم داخل الحالة نفسها، ويقارنه في الخطوة نفسها التي يكتب فيها:

</div>

```kotlin
state.update { current ->
    if (current.generation == asking.generation) current.copy(profile = profile) else current
}
```

<div dir="rtl">

## نطاق الأداة

تفحص الأداة <code dir="ltr">StateFlow</code> واحدًا في كل مرة، من خلال كود التطبيق. وإذا لم يكن الكود متاحًا، يمكنها الحكم على ما ظهر على الشاشة. لا تدخل في نطاقها الملفات ولا قواعد البيانات ولا الإشعارات ولا جلسات الخادم. التفاصيل في [docs/METHOD.md](docs/METHOD.md) بالإنجليزية.

كل البيانات وهمية ومحلية. الترخيص: [MIT](LICENSE). والخطان [Noto Naskh Arabic](https://github.com/notofonts/arabic) و[Arimo](https://github.com/googlefonts/arimo) برخصة [SIL Open Font License](client-report/src/main/resources/client-report/fonts/LICENSE.txt).

</div>
