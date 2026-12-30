<div dir="rtl">

# الأداة على تطبيق كتبه شخص آخر

[English](README.md)

[Lissen](https://github.com/GrakovNe/lissen-android) مشغّل مفتوح المصدر على أندرويد لخوادم الكتب الصوتية [Audiobookshelf](https://www.audiobookshelf.org). كُتب دون علم بهذه الأداة، ولم يُغيَّر فيه شيء من أجل الاختبار.

السؤال: شخصان يستخدمان الهاتف نفسه. طلب الأول قائمة ما استمع إليه ثم خرج مباشرة. هل يمكن أن تظهر قائمته على شاشة المكتبة عند الثاني؟

## النتائج

الإصدار 1.14.4 من Lissen، وتحديدًا [<code dir="ltr">2d317af</code>](https://github.com/GrakovNe/lissen-android/tree/2d317afb44db73ce1f61e8c5ddc60dd7f0e3c2f9)، بصنفه <code dir="ltr">LibraryViewModel</code> كما هو:

| | السيناريوهات الناجحة |
|---|---|
| Lissen كما هو | **11 من 11** |
| الشاشة نفسها، لو بقيت بعد خروج المستخدم | 2 من 11 |

لا يسأل الـ ViewModel في Lissen لمن يعود الرد الذي وصله. ومع ذلك فهو آمن، لأن الانتقال إلى شاشة الدخول يزيل شاشة المكتبة ومعها الـ ViewModel. يبيّن السطر الثاني أن هذا هو ما يحميه، وأن الأداة تلاحظ غيابه، مثلًا بعد تعديل في التنقل بين الشاشات.

يخص هذا شاشة واحدة من التطبيق وما تحتفظ به في الذاكرة. لم يُفحص المشغّل، ولا الملفات على الهاتف، ولا الخادم.

## جرّبه بنفسك

تحتاج إلى Java 25 وAndroid SDK:

</div>

```sh
git clone https://github.com/AhmedSec8/android-session-isolation.git
git clone https://github.com/GrakovNe/lissen-android.git
cd lissen-android
git checkout 2d317afb44db73ce1f61e8c5ddc60dd7f0e3c2f9
mkdir -p app/src/test/kotlin/org/grakovne/lissen/isolation
cp ../android-session-isolation/examples/lissen/test/*.kt app/src/test/kotlin/org/grakovne/lissen/isolation/
./gradlew --init-script ../android-session-isolation/examples/lissen/kit.init.gradle.kts :app:testDebugUnitTest --tests '*LibraryIsolationTest'
```

<div dir="rtl">

يضيف الملف [<code dir="ltr">kit.init.gradle.kts</code>](kit.init.gradle.kts) الأداة إلى اختبارات Lissen من الخارج. أما في تطبيقك فاكتب السطرين المذكورين في [الشرح](../../README.ar.md) داخل ملفات البناء.

كل ما احتاجه الأمر هو ملف [<code dir="ltr">LibraryIsolationTest.kt</code>](test/LibraryIsolationTest.kt). الخادم وحده وهمي، وبالطريقة نفسها المستخدمة في اختبارات Lissen.

</div>
