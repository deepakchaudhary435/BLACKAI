package com.blackai.sensors

import android.Manifest
import android.app.Activity
import android.app.ActivityManager
import android.app.AlertDialog
import android.content.Intent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.IntentFilter
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.view.ViewGroup
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.CountDownTimer
import android.os.Looper
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.database.FirebaseDatabase
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.Query
import com.google.firebase.Firebase
import com.google.firebase.initialize
import com.google.firebase.appcheck.appCheck
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.GenerativeBackend
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

class MainActivity : Activity() {
    private lateinit var status: TextView
    private lateinit var signalLog: TextView
    private lateinit var dashboard: TextView
    private lateinit var voiceLanguageButton: Button
    private lateinit var mainContentView: View
    private lateinit var pageHost: android.widget.FrameLayout
    private val pageViews = linkedMapOf<String, View>()
    private val createBackupRequest = 51
    private val restoreBackupRequest = 52
    private val voicePermissionRequest = 61
    private val locationPermissionRequest = 71
    private val liveLocationPermissionRequest = 72
    private var pendingLiveContactIndex = -1
    private var voiceSosReceiverRegistered = false
    private val voiceSosReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == voiceSosCandidateAction &&
                getSharedPreferences("blackai_emergency", MODE_PRIVATE).getBoolean("voice_sos_countdown_enabled", false) &&
                !isFinishing && !isDestroyed) {
                logEmergencyAction("Voice distress phrase candidate: countdown opened; user confirmation required")
                startSosCountdown()
            }
        }
    }
    private val voiceSosCandidateAction = "com.blackai.sensors.VOICE_SOS_CANDIDATE"
    private val firebaseAuth by lazy { FirebaseAuth.getInstance() }
    private val aiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var lastShakeAlertAt = 0L
    private var sosCountdown: CountDownTimer? = null
    private var sosCountdownDialog: AlertDialog? = null
    private val shakeSensorManager by lazy { getSystemService(SENSOR_SERVICE) as SensorManager }
    private val shakeListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            val x = event.values[0]
            val y = event.values[1]
            val z = event.values[2]
            val magnitude = kotlin.math.sqrt(x * x + y * y + z * z)
            val now = System.currentTimeMillis()
            if (magnitude > 25f && now - lastShakeAlertAt > 15000L &&
                firebaseAuth.currentUser != null && ::mainContentView.isInitialized &&
                mainContentView.parent != null) {
                lastShakeAlertAt = now
                showShakeAlertConfirmation()
            }
        }
        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
    }
    private val dashboardHandler = Handler(Looper.getMainLooper())
    private val dashboardRefreshTask = object : Runnable {
        override fun run() {
            if (::dashboard.isInitialized) refreshDashboard()
            dashboardHandler.postDelayed(this, 2000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (BuildConfig.DEBUG) {
            Firebase.initialize(context = this)
            runCatching {
                val factoryClass = Class.forName("com.google.firebase.appcheck.debug.DebugAppCheckProviderFactory")
                val factory = factoryClass.getMethod("getInstance").invoke(null) as com.google.firebase.appcheck.AppCheckProviderFactory
                Firebase.appCheck.installAppCheckProviderFactory(factory)
            }
        }
        cleanupExpiredLiveLocationRecord()
        val root=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL; setBackgroundColor(Color.rgb(9,16,31)) }
        root.addView(TextView(this).apply { text="BLACKAI  •  PERSONAL SAFETY"; textSize=19f; gravity=android.view.Gravity.CENTER; setTextColor(Color.WHITE); setPadding(16,18,16,16) })
        pageHost=android.widget.FrameLayout(this)
        root.addView(pageHost,LinearLayout.LayoutParams(-1,0,1f))
        val nav=LinearLayout(this).apply { orientation=LinearLayout.HORIZONTAL; gravity=android.view.Gravity.CENTER; setPadding(4,8,4,8); setBackgroundColor(Color.rgb(14,25,43)) }
        listOf(Triple("home","⌂","Home"),Triple("safety","🛡️","Safety"),Triple("emergency","🚨","SOS"),Triple("support","🆘","Support"),Triple("profile","👤","Profile")).forEach { item ->
            nav.addView(Button(this).apply {
                text=item.second+"\n"+item.third; textSize=11f; isAllCaps=false; setTextColor(Color.WHITE); setPadding(2,8,2,8)
                background=GradientDrawable().apply { setColor(Color.rgb(19,31,51)); cornerRadius=18f }
                setOnClickListener { showPage(item.first) }
            },LinearLayout.LayoutParams(0,-2,1f).apply { setMargins(3,0,3,0) })
        }
        root.addView(nav); mainContentView=root
        fun createPage(id:String,title:String,subtitle:String):LinearLayout {
            val body=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL; setPadding(22,22,22,28) }
            body.addView(TextView(this).apply { text=title; textSize=24f; setTextColor(Color.rgb(74,220,218)); setPadding(0,4,0,8) })
            body.addView(TextView(this).apply { text=subtitle; textSize=14f; setTextColor(Color.rgb(190,204,222)); setPadding(0,0,0,18) })
            pageViews[id]=ScrollView(this).apply { isFillViewport=true; addView(body); setBackgroundColor(Color.rgb(9,16,31)) }
            return body
        }
        fun action(page:LinearLayout,label:String,detail:String="",click:()->Unit) {
            page.addView(Button(this).apply {
                text=if(detail.isBlank()) label else "$label\n$detail"; textSize=15f; isAllCaps=false; minHeight=58
                gravity=android.view.Gravity.CENTER_VERTICAL; setTextColor(Color.WHITE); setPadding(20,12,20,12)
                background=GradientDrawable().apply { setColor(Color.rgb(19,31,51)); cornerRadius=22f; setStroke(1,Color.rgb(50,104,145)) }
                setOnClickListener { click() }
            },LinearLayout.LayoutParams(-1,-2).apply { setMargins(0,6,0,6) })
        }
        fun info(page:LinearLayout,message:String) {
            page.addView(TextView(this).apply { text=message; textSize=14f; setTextColor(Color.rgb(190,204,222)); setPadding(4,10,4,14) })
        }
        val home=createPage("home","Welcome to BLACKAI","आपकी सुरक्षा, हमारी प्राथमिकता")
        status=TextView(this).apply { text="Monitoring बंद है"; textSize=15f; setTextColor(Color.WHITE); setPadding(14,12,14,12); background=GradientDrawable().apply { setColor(Color.rgb(19,31,51)); cornerRadius=16f } }
        home.addView(status)
        dashboard=TextView(this).apply { textSize=15f; setTextColor(Color.WHITE); setPadding(14,14,14,14); background=GradientDrawable().apply { setColor(Color.rgb(19,31,51)); cornerRadius=16f } }
        home.addView(TextView(this).apply { text="आपका Safety Dashboard"; textSize=19f; setTextColor(Color.rgb(74,220,218)); setPadding(0,20,0,8) })
        home.addView(dashboard)
        info(home,"हर सुविधा अपने अलग पेज पर खुलेगी। आपातकाल में BLACKAI को अकेला सहायता माध्यम न मानें।")
        action(home,"🛡️ Safety Tools","Motion और Voice Detection") { showPage("safety") }
        action(home,"🚨 Emergency & SOS","112, Emergency Tools और Checklist") { showPage("emergency") }
        action(home,"📍 Location Sharing","आपकी अनुमति से लोकेशन साझा करें") { showPage("location") }
        action(home,"👥 Trusted Contacts","संपर्क जोड़ें और देखें") { showPage("contacts") }
        action(home,"🤖 BLACKAI Assistant","AI Chat और History") { showPage("assistant") }
        action(home,"🕘 Activity & History","Recent Activity और Sensor Log") { showPage("history") }
        action(home,"💾 Backup & Recovery","Backup, Restore और Export") { showPage("backup") }
        action(home,"🆘 Help & Support","रिपोर्ट भेजें और जवाब देखें") { showPage("support") }
        action(home,"👤 My Profile","अकाउंट और Logout") { showPage("profile") }

        val safety=createPage("safety","🛡️ Safety Tools","सेंसर आधारित प्रयोगात्मक सुरक्षा संकेत")
        info(safety,"BLACKAI Distress Detection: मदद/बचाओ और कुछ खतरे बताने वाले वाक्य पहचानने की कोशिश करता है। एक तेज़ पुकार और कई संकेत—दोनों candidate signal बन सकते हैं। एक ही phrase दोहरने पर TV/Radio जैसी media आवाज़ का शक दर्ज होता है। यह असली media-source पहचान नहीं है; टीवी/रेडियो की आवाज़ को भरोसेमंद तरीके से अलग करना अभी संभव नहीं। कोई automatic call/SMS/location alert नहीं भेजा जाता। Mic चालू होने पर स्थायी notification दिखती है; सुरक्षित परीक्षण करें।")
        action(safety,"Motion Monitoring शुरू करें","स्थायी Notification आवश्यक") {
            if(Build.VERSION.SDK_INT>=33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)!=PackageManager.PERMISSION_GRANTED)
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS),41) else startMonitoring()
        }
        action(safety,"Motion Monitoring बंद करें") { stopService(Intent(this,MotionMonitorService::class.java)); status.text="Monitoring बंद है"; refreshDashboard() }
        voiceLanguageButton=Button(this).apply { text="Voice भाषा चुनें: "+currentVoiceLanguageName(); isAllCaps=false; setOnClickListener { chooseVoiceLanguage() } }
        safety.addView(voiceLanguageButton)
        action(safety,"Voice Detection शुरू करें","माइक्रोफोन अनुमति आवश्यक") {
            val permissions=if(Build.VERSION.SDK_INT>=33) arrayOf(Manifest.permission.RECORD_AUDIO,Manifest.permission.POST_NOTIFICATIONS) else arrayOf(Manifest.permission.RECORD_AUDIO)
            if(checkSelfPermission(Manifest.permission.RECORD_AUDIO)!=PackageManager.PERMISSION_GRANTED) requestPermissions(permissions,voicePermissionRequest) else startVoiceMonitoring()
        }
        action(safety,"Voice Detection बंद करें") { stopService(Intent(this,VoiceMonitorService::class.java)); status.text="Voice Detection बंद करने का अनुरोध भेजा गया।"; refreshDashboard() }
        action(safety,"🎙️ Voice SOS Countdown — सेटिंग") {
            val prefs = getSharedPreferences("blackai_emergency", MODE_PRIVATE)
            val enabled = prefs.getBoolean("voice_sos_countdown_enabled", false)
            AlertDialog.Builder(this).setTitle("Voice SOS Countdown")
                .setMessage("यह विकल्प केवल ऐप स्क्रीन पर खुली होने पर काम करेगा। मदद-जैसा phrase पहचाने जाने पर 15 सेकंड का स्पष्ट countdown दिखेगा। आप cancel कर सकते हैं। Countdown पूरा होने पर भी SMS/कॉल/location स्वतः नहीं भेजी जाएगी—SOS पुष्टि स्क्रीन खुलेगी। आवाज़ पहचान गलत हो सकती है।")
                .setNegativeButton("रद्द करें", null)
                .setPositiveButton(if (enabled) "बंद करें" else "मैं समझता/समझती हूँ — चालू करें") { _, _ ->
                    prefs.edit().putBoolean("voice_sos_countdown_enabled", !enabled).apply()
                    Toast.makeText(this, if (!enabled) "Voice SOS countdown चालू" else "Voice SOS countdown बंद", Toast.LENGTH_LONG).show()
                }.show()
        }

        action(safety,"🚨 Hands-free Automatic SOS सेटअप","पहले trusted contacts और permissions सेट करें; emergency में button नहीं दबाना होगा") { setupHandsFreeSos() }
        action(safety,"YAMNet Audio Scene Check शुरू करें","Voice Detection बंद करके अलग से चलाएँ") {
            AlertDialog.Builder(this)
                .setTitle("YAMNet Audio Check")
                .setMessage("यह अलग mic session शुरू करेगा और स्थायी notification दिखाएगा। पहले Voice Detection बंद होगी, क्योंकि Android पर दो सेवाएँ एक mic साझा नहीं कर सकतीं। ऑडियो रिकॉर्ड/अपलोड नहीं होगा; केवल ध्वनि-श्रेणी का अनुमान स्थानीय रूप से दिखेगा।")
                .setNegativeButton("रद्द करें",null)
                .setPositiveButton("जारी रखें") { _,_ ->
                    stopService(Intent(this,VoiceMonitorService::class.java))
                    if(checkSelfPermission(Manifest.permission.RECORD_AUDIO)!=PackageManager.PERMISSION_GRANTED) {
                        requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO,Manifest.permission.POST_NOTIFICATIONS),62)
                    } else startYamnetSceneMonitoring()
                }.show()
        }
        action(safety,"YAMNet Audio Scene Check बंद करें") {
            stopService(Intent(this,YamnetSceneMonitorService::class.java))
            status.text="YAMnet Audio Check बंद करने का अनुरोध भेजा गया।"
        }

        val emergency=createPage("emergency","🚨 Emergency & SOS","आपातकालीन सहायता के लिए जरूरी टूल")
        info(emergency,"SOS Countdown केवल ऐप में दिखाई देने वाला 15 सेकंड का स्थानीय अलर्ट है। पूरा होने पर Emergency SMS की पुष्टि स्क्रीन खुलेगी; संदेश भेजना और कॉल करना आपके नियंत्रण में रहेगा। BLACKAI अपने आप पुलिस या संपर्कों को कॉल/SMS नहीं भेजता।")
        action(emergency,"112 Emergency Call","फोन का Dialer खुलेगा") { confirmEmergencyDial() }
        action(emergency,"Emergency Control Center") { showEmergencyControlCenter() }
        action(emergency,"🆘 ONE-TAP SOS","पहले पुष्टि करें, फिर SMS ऐप खुलेगा") { confirmEmergencyAlert() }
        action(emergency,"⏱️ SOS Countdown — 15 सेकंड","गलत अलर्ट हो तो रद्द करें; बाद में SMS की पुष्टि जरूरी") { startSosCountdown() }
        action(emergency,"📍 SOS + Current Location","एक बार की लोकेशन SMS में जोड़ें") { prepareEmergencySmsWithLocation() }
        action(emergency,"📳 Shake Alert","ऐप खुला रहने पर तेज़ shake पहचानें") { showShakeAlertInfo() }
        action(emergency,"📴 Offline SMS Mode","इंटरनेट के बिना SMS ऐप में संदेश तैयार करें") { prepareEmergencySms() }
        action(emergency,"🧠 Danger Signals (Experimental)","Motion / Voice रिकॉर्ड का सारांश") { showDangerSignalSummary() }
        action(emergency,"Emergency SMS तैयार करें") { prepareEmergencySms() }
        action(emergency,"Safety Checklist") { showSafetyChecklist() }
        action(emergency,"Emergency Activity History") { showEmergencyHistory() }

        val location=createPage("location","📍 Location Sharing","आपकी अनुमति से अधिकतम 5 घंटे")
        info(location,"Live Location केवल आपके Start दबाने पर चालू होगी। Trusted Contact को SMS में लिंक मिलेगा, लेकिन संदेश आपको स्वयं भेजना होगा। फोन पर लगातार नोटिफिकेशन रहेगा; Stop दबाकर कभी भी बंद करें। लिंक पाने वाला व्यक्ति आपकी लोकेशन देख सकता है—इसे निजी रखें।")
        action(location,"▶ Trusted Contact के साथ Live Location शुरू करें") { startLiveLocationSharing() }
        action(location,"■ Live Location बंद करें") { stopLiveLocationSharing() }
        action(location,"मेरी वर्तमान लोकेशन एक बार साझा करें") { requestAndShareLocation() }

        val contacts=createPage("contacts","👥 Trusted Contacts","अपने भरोसेमंद संपर्क मैनेज करें")
        action(contacts,"भरोसेमंद संपर्क जोड़ें") { addTrustedContact() }
        action(contacts,"मेरे भरोसेमंद संपर्क देखें") { showTrustedContacts() }
        action(contacts,"Trusted Contact को कॉल करें","Dialer खुलेगा; कॉल आप स्वयं शुरू करेंगे") { callTrustedContact() }

        val assistant=createPage("assistant","🤖 BLACKAI Assistant","AI Chat और History")
        info(assistant,"AI जवाब इंटरनेट और उपलब्ध सेवा पर निर्भर करते हैं।")
        action(assistant,"AI Assistant खोलें") { showAiChatCenter() }

        val history=createPage("history","🕘 Activity & History","फोन में सेव स्थानीय रिकॉर्ड")
        signalLog=TextView(this).apply { textSize=14f; setTextColor(Color.WHITE); setPadding(12,12,12,12) }
        history.addView(signalLog)
        action(history,"Recent Activity") { showRecentActivity() }
        action(history,"Emergency Activity History") { showEmergencyHistory() }
        action(history,"Refresh Sensor Log") { refreshSignalLog(); refreshDashboard(); Toast.makeText(this,"History अपडेट हुई।",Toast.LENGTH_SHORT).show() }

        val backup=createPage("backup","💾 Backup & Recovery","अपना स्थानीय डेटा सुरक्षित रखें")
        info(backup,"Backup फ़ाइल निजी रखें। Restore करने से मौजूदा स्थानीय रिकॉर्ड बदल सकते हैं।")
        action(backup,"Backup History — फ़ाइल में सेव करें") { createBackupFile() }
        action(backup,"Restore History — बैकअप वापस लाएँ") { chooseBackupFile() }
        action(backup,"Export History / साझा करें") { exportHistory() }
        action(backup,"Delete History / इतिहास मिटाएँ") { confirmClearHistory() }

        val support=createPage("support","🆘 Help & Support","BLACKAI सहायता टीम से संपर्क")
        action(support,"समस्या या सुझाव भेजें") { showSupportCenter() }
        action(support,"मेरी सहायता रिपोर्ट और जवाब देखें") { showMySupportReports() }
        action(support,"🛠️ Admin Panel — सहायता रिपोर्ट प्रबंधित करें") { showSupportAdminPanel() }

        val profile=createPage("profile","👤 My Profile","आपका BLACKAI अकाउंट")
        action(profile,"मेरी Profile देखें") { showAccountCenter() }
        action(profile,"🎨 App Theme बदलें","Dark, Light और Ocean themes") { showThemePicker() }
        action(profile,"🚪 Logout — अकाउंट से बाहर निकलें") {
            val user=firebaseAuth.currentUser
            if(user==null) showAuthLanding() else AlertDialog.Builder(this).setTitle("Logout करें?")
                .setMessage("क्या आप "+(user.email ?: "इस अकाउंट")+" से लॉगआउट करना चाहते हैं?")
                .setNegativeButton("रद्द करें",null)
                .setPositiveButton("Logout") { _,_ -> firebaseAuth.signOut(); Toast.makeText(this,"आप लॉगआउट हो गए।",Toast.LENGTH_SHORT).show(); showAuthLanding() }.show()
        }
        if(BuildConfig.DEBUG) action(support,"App Check जाँच (अस्थायी Debug)") { showAppCheckDiagnostics() }
        refreshSignalLog()
        refreshDashboard()
        showIntroThenContinue()
    }

    private fun showIntroThenContinue() {
        val html = """
        <!doctype html><html><head><meta name="viewport" content="width=device-width,initial-scale=1"><style>
        *{box-sizing:border-box}body{margin:0;height:100vh;display:flex;align-items:center;justify-content:center;background:radial-gradient(ellipse at 50% 42%,#102b4d 0%,#070d18 48%,#030509 100%);color:#fff;font-family:Arial}
        .card{width:90%;max-width:440px;text-align:center;padding:28px 18px;border:1px solid #28558a;border-radius:28px;background:linear-gradient(155deg,#10213a,#070b13);box-shadow:0 0 55px #087bff55;animation:rise .8s ease both}
        .logo{width:min(62vw,235px);height:auto;filter:drop-shadow(0 0 12px #168cffaa);transform:scale(.35);opacity:0;animation:logoZoom 1.65s cubic-bezier(.16,.85,.25,1) .18s forwards,logoGlow 2.4s ease-in-out 1.8s infinite alternate}
        .light{position:absolute;top:-35%;left:-70%;width:55%;height:170%;transform:rotate(25deg);background:linear-gradient(90deg,transparent,#ffffff22,#78c7ff99,#ffffff22,transparent);filter:blur(9px);animation:beam 2.2s ease-out .55s 1 forwards;pointer-events:none}
        .card{position:relative;overflow:hidden}
        h1{font-size:48px;font-style:italic;letter-spacing:2px;margin:6px 0 10px}h1 span{color:#ed3049}.tag{font-size:12px;font-weight:bold;letter-spacing:2px;color:#d5e5fa}
        .line{width:112px;height:4px;border-radius:5px;margin:18px auto;background:linear-gradient(90deg,#167dff,#fff,#ed3049);box-shadow:0 0 16px #55aaff}.sub{font-size:14px;color:#afc2dc}
        @keyframes logoZoom{0%{transform:scale(.35);opacity:0}65%{transform:scale(1.13);opacity:1}100%{transform:scale(1);opacity:1}}
        @keyframes logoGlow{from{filter:drop-shadow(0 0 10px #168cff88)}to{filter:drop-shadow(0 0 34px #45baff) drop-shadow(0 0 12px #ed3049)}}
        @keyframes beam{0%{left:-70%;opacity:0}25%{opacity:1}100%{left:130%;opacity:0}}
        @keyframes rise{from{opacity:0;transform:translateY(18px)}to{opacity:1;transform:none}}
        </style></head><body><div class="card"><div class="light"></div><img class="logo" src="blackai-logo.svg"><h1>BLACK<span>AI</span></h1>
        <div class="tag">PERSONAL SAFETY • SMART PROTECTION</div><div class="line"></div><div class="sub">आपकी सुरक्षा, हमारी प्राथमिकता</div></div></body></html>
        """.trimIndent()
        val splash=android.webkit.WebView(this).apply {
            settings.javaScriptEnabled=false
            setBackgroundColor(Color.rgb(3,5,9))
            loadDataWithBaseURL("file:///android_asset/",html,"text/html","UTF-8",null)
        }
        setContentView(splash)
        dashboardHandler.postDelayed({
            if(isFinishing || isDestroyed) return@postDelayed
            splash.animate().alpha(0f).setDuration(500).withEndAction {
                if(firebaseAuth.currentUser==null) showAuthLanding() else showMainApp()
            }.start()
        },3800L)
    }

    private fun showAuthLanding() {
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = android.view.Gravity.CENTER_HORIZONTAL
            setPadding(36, 64, 36, 40)
        }
        layout.addView(TextView(this).apply {
            text = "BLACKAI"
            textSize = 32f
            gravity = android.view.Gravity.CENTER
            setPadding(0, 24, 0, 12)
        })
        layout.addView(TextView(this).apply {
            text = "Smart Motion Safety"
            textSize = 18f
            gravity = android.view.Gravity.CENTER
            setPadding(0, 0, 0, 28)
        })
        layout.addView(TextView(this).apply {
            text = "ऐप के फीचर्स इस्तेमाल करने के लिए पहले अपने BLACKAI अकाउंट में Login करें या नया अकाउंट बनाएँ।"
            textSize = 16f
            gravity = android.view.Gravity.CENTER
            setPadding(0, 8, 0, 28)
        })
        layout.addView(Button(this).apply {
            text = "🔐 Login"
            setOnClickListener { showAuthForm("login") }
        })
        layout.addView(Button(this).apply {
            text = "📝 Create Account — नया अकाउंट बनाएँ"
            setOnClickListener { showAuthForm("register") }
        })
        layout.addView(Button(this).apply {
            text = "पासवर्ड भूल गए? — Reset"
            setOnClickListener { showPasswordReset() }
        })
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            addView(layout)
        }
        applyPremiumTheme(scroll)
        setContentView(scroll)
    }

    private fun showMainApp() {
        applyAppTheme(mainContentView)
        setContentView(mainContentView)
        showPage("home")
        refreshSignalLog()
        refreshDashboard()
        checkBackupReminder()
    }

    private fun showThemePicker() {
        val names = arrayOf("Dark — काला / नीला", "Light — सफेद", "Ocean — गहरा नीला")
        val prefs = historyPrefs()
        val selected = prefs.getInt("app_theme", 0).coerceIn(0, 2)
        AlertDialog.Builder(this)
            .setTitle("BLACKAI का Theme चुनें")
            .setSingleChoiceItems(names, selected) { dialog, which ->
                prefs.edit().putInt("app_theme", which).apply()
                showPage("home")
                applyAppTheme(mainContentView)
                dialog.dismiss()
                Toast.makeText(this, names[which] + " Theme लागू हो गई।", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("बंद करें", null)
            .show()
    }

    private fun applyAppTheme(view: View) {
        val theme = historyPrefs().getInt("app_theme", 0).coerceIn(0, 2)
        val background = when (theme) {
            1 -> Color.rgb(244, 247, 252)
            2 -> Color.rgb(5, 24, 48)
            else -> Color.rgb(9, 16, 31)
        }
        val panel = when (theme) {
            1 -> Color.rgb(225, 235, 247)
            2 -> Color.rgb(12, 43, 75)
            else -> Color.rgb(19, 31, 51)
        }
        val primaryText = if (theme == 1) Color.rgb(24, 38, 56) else Color.WHITE
        val accent = when (theme) {
            1 -> Color.rgb(0, 112, 180)
            2 -> Color.rgb(77, 204, 235)
            else -> Color.rgb(74, 220, 218)
        }
        when (view) {
            is ScrollView, is LinearLayout, is android.widget.FrameLayout -> view.setBackgroundColor(background)
        }
        if (view is Button) {
            view.setTextColor(primaryText)
            view.background = GradientDrawable().apply {
                setColor(panel)
                cornerRadius = 22f
                setStroke(1, accent)
            }
        } else if (view is TextView) {
            view.setTextColor(if (view.textSize >= 19f) accent else primaryText)
        }
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) applyAppTheme(view.getChildAt(index))
        }
    }

    private fun showPage(id: String) {
        val targetId = if (pageViews.containsKey(id)) id else "home"
        val page = pageViews[targetId] ?: return
        pageHost.removeAllViews()
        pageHost.addView(page, android.widget.FrameLayout.LayoutParams(-1, -1))
        applyAppTheme(page)
        if (targetId == "history") refreshSignalLog()
        if (targetId == "home" || targetId == "safety") refreshDashboard()
    }

    override fun onResume() {
        super.onResume()
        if (!voiceSosReceiverRegistered) {
            val filter = IntentFilter(voiceSosCandidateAction)
            if (Build.VERSION.SDK_INT >= 33) registerReceiver(voiceSosReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            else registerReceiver(voiceSosReceiver, filter)
            voiceSosReceiverRegistered = true
        }
        if (::signalLog.isInitialized) refreshSignalLog()
        dashboardHandler.removeCallbacks(dashboardRefreshTask)
        dashboardHandler.post(dashboardRefreshTask)
        // Shake detection runs in the user-started foreground MotionMonitorService,
        // so it continues when this Activity is not visible.
    }

    override fun onPause() {
        if (voiceSosReceiverRegistered) {
            try { unregisterReceiver(voiceSosReceiver) } catch (_: Exception) {}
            voiceSosReceiverRegistered = false
        }
        // MotionMonitorService owns the sensor listener across Activity pause.        dashboardHandler.removeCallbacks(dashboardRefreshTask)
        super.onPause()
    }

    override fun onDestroy() {
        sosCountdown?.cancel()
        sosCountdown = null
        sosCountdownDialog?.dismiss()
        sosCountdownDialog = null
        aiScope.cancel()
        super.onDestroy()
    }


    /**
     * Premium BLACKAI dark dashboard styling. This changes presentation only;
     * existing consent, monitoring, history, backup and restore actions remain intact.
     */
    private fun applyPremiumTheme(view: View) {
        val navy = Color.rgb(9, 16, 31)
        val panel = Color.rgb(19, 31, 51)
        val cyan = Color.rgb(74, 220, 218)
        val white = Color.rgb(239, 245, 250)

        if (view is ScrollView) view.setBackgroundColor(navy)
        if (view is LinearLayout) {
            view.setBackgroundColor(navy)
            view.setPadding(28, 40, 28, 36)
        }
        if (view is Button) {
            view.setTextColor(white)
            view.textSize = 15f
            view.isAllCaps = false
            view.minHeight = 54
            view.setPadding(22, 14, 22, 14)
            view.background = GradientDrawable().apply {
                setColor(panel)
                cornerRadius = 24f
                setStroke(2, cyan)
            }
        } else if (view is TextView) {
            view.setTextColor(white)
            if (view.textSize >= 20f) {
                view.setTextColor(cyan)
                view.setPadding(0, 22, 0, 10)
            } else {
                view.setLineSpacing(3f, 1.08f)
            }
        }
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) {
                applyPremiumTheme(view.getChildAt(index))
            }
        }
    }

    private fun showAccountCenter() {
        val user = firebaseAuth.currentUser
        if (user != null) {
            val createdAt = user.metadata?.creationTimestamp ?: 0L
            val registrationDate = if (createdAt > 0L) DateFormat.getDateTimeInstance().format(Date(createdAt)) else "उपलब्ध नहीं"
            val photoText = if (user.photoUrl != null) "उपलब्ध — Preview खोल सकते हैं" else "सेट नहीं है"
            val details = "नाम: ${user.displayName ?: "सेट नहीं"}\\n" +
                "लॉगिन ईमेल: ${user.email ?: "उपलब्ध नहीं"}\\n" +
                "ईमेल सत्यापित: ${if (user.isEmailVerified) "हाँ" else "नहीं"}\\n" +
                "रजिस्ट्रेशन: $registrationDate\\n" +
                "प्रोफाइल फोटो: $photoText\\n\\n" +
                "यह जानकारी Firebase अकाउंट से पढ़ी गई है।"
            val actions = mutableListOf("ईमेल verification दोबारा भेजें")
            if (user.photoUrl != null) actions.add("Profile Photo Preview खोलें")
            actions.add("Logout")
            AlertDialog.Builder(this)
                .setTitle("BLACKAI — मेरी Profile")
                .setMessage(details)
                .setItems(actions.toTypedArray()) { _, which ->
                    when (actions[which]) {
                        "ईमेल verification दोबारा भेजें" -> user.sendEmailVerification()
                            .addOnCompleteListener(this) { task ->
                                Toast.makeText(this, if (task.isSuccessful) "Verification ईमेल भेजा गया।" else "ईमेल नहीं भेजा जा सका।", Toast.LENGTH_LONG).show()
                            }
                        "Profile Photo Preview खोलें" -> user.photoUrl?.let { photoUri ->
                            try { startActivity(Intent(Intent.ACTION_VIEW, photoUri)) }
                            catch (_: Exception) { Toast.makeText(this, "Photo Preview उपलब्ध नहीं है।", Toast.LENGTH_LONG).show() }
                        }
                        "Logout" -> {
                            firebaseAuth.signOut()
                            Toast.makeText(this, "आप लॉगआउट हो गए।", Toast.LENGTH_SHORT).show()
                            showAuthLanding()
                        }
                    }
                }
                .setNegativeButton("बंद करें", null)
                .show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("BLACKAI अकाउंट")
            .setItems(arrayOf("लॉगिन", "नया अकाउंट बनाएँ", "पासवर्ड रीसेट")) { _, which ->
                when (which) {
                    0 -> showAuthForm("login")
                    1 -> showAuthForm("register")
                    2 -> showPasswordReset()
                }
            }
            .setNegativeButton("रद्द करें", null)
            .show()
    }

    private fun showAuthForm(mode: String) {
        val email = android.widget.EditText(this).apply {
            hint = "ईमेल"
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
        }
        val password = android.widget.EditText(this).apply {
            hint = "पासवर्ड (कम से कम 6 अक्षर)"
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 8, 32, 0)
            addView(email)
            addView(password)
        }
        AlertDialog.Builder(this).setTitle(if (mode == "register") "नया BLACKAI अकाउंट" else "BLACKAI Login")
            .setView(panel)
            .setNegativeButton("रद्द करें", null)
            .setPositiveButton(if (mode == "register") "रजिस्टर करें" else "लॉगिन") { _, _ ->
                val mail = email.text.toString().trim()
                val pass = password.text.toString()
                if (!android.util.Patterns.EMAIL_ADDRESS.matcher(mail).matches() || pass.length < 6) {
                    Toast.makeText(this, "सही ईमेल और कम से कम 6 अक्षर का पासवर्ड भरें।", Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                val task = if (mode == "register") firebaseAuth.createUserWithEmailAndPassword(mail, pass)
                    else firebaseAuth.signInWithEmailAndPassword(mail, pass)
                task.addOnCompleteListener(this) { result ->
                    if (result.isSuccessful) {
                        if (mode == "register") firebaseAuth.currentUser?.sendEmailVerification()
                        val message = if (mode == "register") "अकाउंट बन गया। ईमेल verification लिंक जाँचें।" else "लॉगिन सफल।"
                        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
                        showMainApp()
                    } else {
                        Toast.makeText(this, "Firebase अकाउंट नहीं खुला: ${result.exception?.localizedMessage ?: "कृपया सेटिंग जाँचें"}", Toast.LENGTH_LONG).show()
                    }
                }
            }.show()
    }

    private fun showPasswordReset() {
        val email = android.widget.EditText(this).apply {
            hint = "रजिस्टर्ड ईमेल"
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
        }
        AlertDialog.Builder(this).setTitle("पासवर्ड रीसेट")
            .setView(email)
            .setNegativeButton("रद्द करें", null)
            .setPositiveButton("रीसेट ईमेल भेजें") { _, _ ->
                val mail = email.text.toString().trim()
                if (!android.util.Patterns.EMAIL_ADDRESS.matcher(mail).matches()) {
                    Toast.makeText(this, "सही ईमेल भरें।", Toast.LENGTH_LONG).show()
                } else {
                    firebaseAuth.sendPasswordResetEmail(mail).addOnCompleteListener(this) { result ->
                        val message = if (result.isSuccessful) "यदि ईमेल अकाउंट मौजूद है तो रीसेट लिंक भेज दिया गया।" else "रीसेट अनुरोध पूरा नहीं हुआ।"
                        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
                    }
                }
            }.show()
    }

    private fun cleanupExpiredLiveLocationRecord() {
        val prefs = getSharedPreferences("blackai_live_location", MODE_PRIVATE)
        val id = prefs.getString("share_id", null) ?: return
        val ownerUid = prefs.getString("owner_uid", null) ?: return
        val expiry = prefs.getLong("expires_at", 0L)
        if (expiry > System.currentTimeMillis()) return
        if (firebaseAuth.currentUser?.uid != ownerUid) return
        val ref = FirebaseDatabase.getInstance().reference.child("liveShares").child(id)
        ref.removeValue().addOnSuccessListener { prefs.edit().clear().apply() }
            .addOnFailureListener {
                ref.updateChildren(mapOf("active" to false, "updatedAt" to System.currentTimeMillis()))
                    .addOnSuccessListener { prefs.edit().clear().apply() }
            }
    }
    private fun startLiveLocationSharing() {
        val user = firebaseAuth.currentUser
        if (user == null) { Toast.makeText(this, "पहले BLACKAI में Login करें।", Toast.LENGTH_LONG).show(); return }
        val contacts = org.json.JSONArray(emergencyPrefs().getString("contacts", "[]"))
        if (contacts.length() == 0) { Toast.makeText(this, "पहले Trusted Contact जोड़ें।", Toast.LENGTH_LONG).show(); return }
        val labels = (0 until contacts.length()).map { i ->
            val item = contacts.getJSONObject(i)
            "${item.optString("name")} — ${item.optString("phone")}"
        }
        AlertDialog.Builder(this).setTitle("किस Trusted Contact को लिंक भेजना है?")
            .setItems(labels.toTypedArray()) { _, index ->
                AlertDialog.Builder(this).setTitle("5 घंटे तक Live Location?")
                    .setMessage("आपकी लोकेशन चुने हुए संपर्क के साथ अधिकतम 5 घंटे शेयर होगी। लिंक पाने वाला व्यक्ति आपकी लोकेशन देख सकेगा। फोन पर स्थायी नोटिफिकेशन रहेगा और आप कभी भी Stop कर सकते हैं। SMS अपने आप नहीं भेजा जाएगा।")
                    .setNegativeButton("रद्द करें", null)
                    .setPositiveButton("मैं सहमत हूँ — आगे बढ़ें") { _, _ ->
                        pendingLiveContactIndex = index
                        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 73)
                        } else if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED && checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
                            requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION), liveLocationPermissionRequest)
                        } else {
                            pendingLiveContactIndex = -1
                            beginLiveLocationSharing(index)
                        }
                    }.show()
            }.setNegativeButton("बंद करें", null).show()
    }

    private fun beginLiveLocationSharing(contactIndex: Int) {
        val user = firebaseAuth.currentUser ?: return
        val contacts = org.json.JSONArray(emergencyPrefs().getString("contacts", "[]"))
        if (contactIndex !in 0 until contacts.length()) return
        val contact = contacts.getJSONObject(contactIndex)
        val phone = contact.optString("phone").trim()
        if (phone.isBlank()) { Toast.makeText(this, "Trusted Contact का नंबर उपलब्ध नहीं है।", Toast.LENGTH_LONG).show(); return }
        val bytes = ByteArray(24)
        java.security.SecureRandom().nextBytes(bytes)
        val shareId = bytes.joinToString("") { "%02x".format(it) }
        val expiresAt = System.currentTimeMillis() + 5L * 60L * 60L * 1000L
        val serviceIntent = Intent(this, LiveLocationService::class.java).apply {
            putExtra(LiveLocationService.EXTRA_SHARE_ID, shareId)
            putExtra(LiveLocationService.EXTRA_UID, user.uid)
            putExtra(LiveLocationService.EXTRA_EXPIRES_AT, expiresAt)
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(serviceIntent) else startService(serviceIntent)
            val link = "https://deepakchaudhary435.github.io/BLACKAI/?live=$shareId"
            val message = "BLACKAI Live Location (अधिकतम 5 घंटे):\n$link\nयह निजी लिंक है। कृपया इसे आगे साझा न करें।"
            val smsIntent = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:" + Uri.encode(phone))).apply { putExtra("sms_body", message) }
            logEmergencyAction("Trusted Contact के लिए Live Location शुरू की")
            startActivity(smsIntent)
            Toast.makeText(this, "Live Location चालू है। SMS जाँचकर स्वयं Send करें।", Toast.LENGTH_LONG).show()
        } catch (error: Exception) {
            Toast.makeText(this, "Live Location शुरू नहीं हो पाई: ${error.localizedMessage ?: "त्रुटि"}", Toast.LENGTH_LONG).show()
            stopLiveLocationSharing()
        }
    }

    private fun stopLiveLocationSharing() {
        val stopIntent = Intent(this, LiveLocationService::class.java).apply { action = LiveLocationService.ACTION_STOP }
        try { startService(stopIntent); logEmergencyAction("Live Location बंद करने का अनुरोध"); Toast.makeText(this, "Live Location बंद करने का अनुरोध भेजा गया।", Toast.LENGTH_SHORT).show() }
        catch (_: Exception) { Toast.makeText(this, "Live Location सेवा पहले से बंद हो सकती है।", Toast.LENGTH_SHORT).show() }
    }
    private fun requestAndShareLocation() {
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED &&
            checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION), locationPermissionRequest)
            return
        }
        fetchOneTimeLocation()
    }

    @Suppress("MissingPermission")
    private fun fetchOneTimeLocation() {
        val manager = getSystemService(LOCATION_SERVICE) as LocationManager
        val provider = when {
            manager.isProviderEnabled(LocationManager.GPS_PROVIDER) -> LocationManager.GPS_PROVIDER
            manager.isProviderEnabled(LocationManager.NETWORK_PROVIDER) -> LocationManager.NETWORK_PROVIDER
            else -> null
        }
        if (provider == null) {
            Toast.makeText(this, "फोन की Location setting चालू करें, फिर दोबारा प्रयास करें।", Toast.LENGTH_LONG).show()
            return
        }
        status.text = "आपकी अनुमति से एक बार लोकेशन प्राप्त की जा रही है…"
        if (Build.VERSION.SDK_INT >= 30) {
            manager.getCurrentLocation(provider, null, mainExecutor) { location ->
                if (location != null) shareLocationToUser(location)
                else Toast.makeText(this, "अभी लोकेशन नहीं मिली। खुले स्थान पर दोबारा प्रयास करें।", Toast.LENGTH_LONG).show()
            }
        } else {
            val listener = object : LocationListener {
                override fun onLocationChanged(location: Location) {
                    manager.removeUpdates(this)
                    shareLocationToUser(location)
                }
                @Deprecated("Deprecated by Android")
                override fun onStatusChanged(providerName: String?, statusCode: Int, extras: Bundle?) {}
                override fun onProviderEnabled(providerName: String) {}
                override fun onProviderDisabled(providerName: String) {}
            }
            try { manager.requestSingleUpdate(provider, listener, Looper.getMainLooper()) }
            catch (_: Exception) { Toast.makeText(this, "लोकेशन नहीं मिल सकी।", Toast.LENGTH_LONG).show() }
        }
    }

    private fun shareLocationToUser(location: Location) {
        val maps = "https://maps.google.com/?q=${location.latitude},${location.longitude}"
        val message = "मेरी BLACKAI लोकेशन (समय: ${DateFormat.getDateTimeInstance().format(Date())}):\n$maps\nकृपया पहले मुझसे संपर्क करें।"
        AlertDialog.Builder(this).setTitle("लोकेशन मिल गई")
            .setMessage("लोकेशन लिंक शेयर करने से पहले जाँचें। इसे भेजना आपकी पसंद है।")
            .setNegativeButton("रद्द करें", null)
            .setPositiveButton("शेयर करें") { _, _ ->
                val send = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, message)
                }
                startActivity(Intent.createChooser(send, "लोकेशन किसके साथ साझा करें?"))
            }.show()
    }



    // Temporary debug-only check. Never display or store the App Check token.
    private fun showAppCheckDiagnostics() {
        val message = TextView(this).apply {
            text = "App Check की जाँच हो रही है…"
            textSize = 16f
            setPadding(28, 20, 28, 20)
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("BLACKAI — App Check Debug")
            .setView(message)
            .setPositiveButton("बंद करें", null)
            .create()
        dialog.show()
        Firebase.appCheck.getAppCheckToken(false)
            .addOnSuccessListener {
                message.text = "App Check से टोकन मिल गया।\n\nध्यान दें: यह केवल टोकन मिलने की जाँच है; इससे यह साबित नहीं होता कि Debug Secret Firebase Console में रजिस्टर है या AI सेवा स्वीकार कर रही है।"
            }
            .addOnFailureListener { error ->
                val detail = (error.localizedMessage ?: error.javaClass.simpleName)
                    .replace(Regex("\\s+"), " ")
                    .take(220)
                message.text = "App Check टोकन नहीं मिला।\nकारण: $detail"
            }
    }

    private fun showAiChatCenter() {
        val user = firebaseAuth.currentUser
        if (user == null) {
            AlertDialog.Builder(this).setTitle("पहले Login करें")
                .setMessage("AI Chat और चैट हिस्ट्री इस्तेमाल करने के लिए पहले BLACKAI में Login करें।")
                .setPositiveButton("ठीक है", null).show()
            return
        }
        val prefs = getSharedPreferences("blackai_ai_chat", MODE_PRIVATE)
        val historyKey = "history_" + user.uid
        val history = org.json.JSONArray(prefs.getString(historyKey, "[]") ?: "[]")
        val messages = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(12, 12, 12, 12) }
        val scroll = ScrollView(this).apply { addView(messages) }
        val question = android.widget.EditText(this).apply {
            hint = "BLACKAI से कुछ पूछें…"; minLines = 2; maxLines = 4
            gravity = android.view.Gravity.TOP
        }
        val statusText = TextView(this).apply { text = "AI जवाब देने के लिए तैयार है। इंटरनेट आवश्यक है।" }
        fun addMessage(who: String, body: String) {
            messages.addView(TextView(this).apply {
                text = who + ": " + body
                textSize = 15f
                setPadding(8, 8, 8, 8)
            })
        }
        for (i in 0 until history.length()) {
            val item = history.optJSONObject(i) ?: continue
            addMessage("आप", item.optString("q"))
            addMessage("BLACKAI", item.optString("a"))
        }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 8, 24, 0)
            addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
            addView(question)
            addView(statusText)
        }
        val dialog = AlertDialog.Builder(this).setTitle("BLACKAI AI Assistant")
            .setView(panel).setNegativeButton("बंद करें", null)
            .setNeutralButton("History खोजें", null).setPositiveButton("भेजें", null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val prompt = question.text.toString().trim()
                if (prompt.isBlank()) { question.error = "पहले अपना सवाल लिखें"; return@setOnClickListener }
                if (prompt.length > 4000) { question.error = "सवाल 4000 अक्षरों से छोटा रखें"; return@setOnClickListener }
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = false
                statusText.text = "BLACKAI जवाब तैयार कर रहा है…"
                aiScope.launch {
                    try {
                        val model = Firebase.ai(backend = GenerativeBackend.googleAI()).generativeModel("gemini-4-hydrogen")
                        val prior = StringBuilder("आप BLACKAI के सहायक हैं। उपयोगकर्ता की भाषा में सरल, सुरक्षित और तथ्यात्मक जवाब दें। आपातकाल में स्थानीय आपात सेवाओं से संपर्क करने की सलाह दें।\n")
                        val start = maxOf(0, history.length() - 6)
                        for (index in start until history.length()) {
                            val item = history.optJSONObject(index) ?: continue
                            prior.append("User: ").append(item.optString("q")).append("\nAssistant: ").append(item.optString("a")).append("\n")
                        }
                        prior.append("User: ").append(prompt)
                        val answer = withContext(Dispatchers.IO) { model.generateContent(prior.toString()).text ?: "जवाब उपलब्ध नहीं हुआ।" }
                        addMessage("आप", prompt)
                        addMessage("BLACKAI", answer)
                        history.put(JSONObject().put("q", prompt).put("a", answer).put("ts", System.currentTimeMillis()))
                        while (history.length() > 30) history.remove(0)
                        prefs.edit().putString(historyKey, history.toString()).apply()
                        question.setText("")
                        statusText.text = "जवाब तैयार है। चैट फोन में सेव हुई।"
                        scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
                    } catch (e: Exception) {
                        val detail = (e.localizedMessage ?: e.javaClass.simpleName)
                            .replace(Regex("\\s+"), " ")
                            .take(240)
                        statusText.text = "AI जवाब नहीं मिल सका। कारण: $detail"
                    } finally {
                        dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = true
                    }
                }
            }
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                val search = android.widget.EditText(this).apply { hint = "चैट में शब्द खोजें" }
                AlertDialog.Builder(this).setTitle("चैट History खोजें").setView(search)
                    .setPositiveButton("खोजें") { _, _ ->
                        val term = search.text.toString().trim()
                        val found = (0 until history.length()).mapNotNull { history.optJSONObject(it) }
                            .filter { it.optString("q").contains(term, true) || it.optString("a").contains(term, true) }
                        val result = found.joinToString("\n\n") { "आप: " + it.optString("q") + "\nBLACKAI: " + it.optString("a") }
                        AlertDialog.Builder(this).setTitle("खोज परिणाम")
                            .setMessage(if (result.isBlank()) "कोई मिलती-जुलती चैट नहीं मिली।" else result.take(12000))
                            .setPositiveButton("ठीक है", null).show()
                    }.setNegativeButton("रद्द करें", null).show()
            }
        }
        dialog.show()
    }

    private fun showSupportCenter() {
        val user = firebaseAuth.currentUser
        if (user == null) {
            AlertDialog.Builder(this).setTitle("पहले Login करें")
                .setMessage("सहायता रिपोर्ट आपके BLACKAI अकाउंट से जोड़ी जाएगी। पहले Firebase Login करें।")
                .setPositiveButton("ठीक है", null).show()
            return
        }
        val input = android.widget.EditText(this).apply {
            hint = "अपनी समस्या या सुझाव लिखें"
            minLines = 3
            maxLines = 6
            gravity = android.view.Gravity.TOP
        }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 8, 32, 0)
            addView(input)
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("BLACKAI सहायता केंद्र")
            .setMessage("रिपोर्ट 5 से 2000 अक्षरों की हो सकती है। इसमें पासवर्ड, OTP या निजी जानकारी न लिखें।")
            .setView(panel)
            .setNegativeButton("रद्द करें", null)
            .setPositiveButton("रिपोर्ट भेजें", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val message = input.text.toString().trim()
                if (message.length !in 5..2000) {
                    input.error = "5 से 2000 अक्षर लिखें"
                    return@setOnClickListener
                }
                val ticket = hashMapOf<String, Any>(
                    "userId" to user.uid,
                    "message" to message,
                    "createdAt" to System.currentTimeMillis(),
                    "status" to "Pending",
                    "priority" to "Medium",
                    "adminReply" to "",
                    "adminReplyAt" to 0L
                )
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = false
                try {
                    FirebaseFirestore.getInstance().collection("supportTickets")
                        .add(ticket)
                        .addOnSuccessListener {
                            logEmergencyAction("BLACKAI सहायता रिपोर्ट भेजी")
                            Toast.makeText(this, "रिपोर्ट भेज दी गई।", Toast.LENGTH_LONG).show()
                            dialog.dismiss()
                        }
                        .addOnFailureListener {
                            dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = true
                            Toast.makeText(this, "रिपोर्ट नहीं भेजी गई। Firestore Rules लागू हैं या नहीं, जाँचें।", Toast.LENGTH_LONG).show()
                        }
                } catch (_: Exception) {
                    dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = true
                    Toast.makeText(this, "Firestore उपलब्ध नहीं है। सेटअप जाँचें।", Toast.LENGTH_LONG).show()
                }
            }
        }
        dialog.show()
    }

    private fun showMySupportReports() {
        val user = firebaseAuth.currentUser
        if (user == null) {
            AlertDialog.Builder(this).setTitle("पहले Login करें")
                .setMessage("अपनी रिपोर्ट देखने के लिए उसी BLACKAI अकाउंट से Login करें जिससे रिपोर्ट भेजी थी।")
                .setPositiveButton("ठीक है", null).show()
            return
        }
        val loading = AlertDialog.Builder(this).setTitle("मेरी सहायता रिपोर्ट")
            .setMessage("रिपोर्ट लोड हो रही हैं…").setNegativeButton("बंद करें", null).create()
        loading.show()
        FirebaseFirestore.getInstance().collection("supportTickets")
            .whereEqualTo("userId", user.uid)
            .orderBy("createdAt", Query.Direction.DESCENDING)
            .limit(20).get()
            .addOnCompleteListener(this) { task ->
                if (!loading.isShowing) return@addOnCompleteListener
                loading.dismiss()
                if (!task.isSuccessful) {
                    AlertDialog.Builder(this).setTitle("रिपोर्ट नहीं खुलीं")
                        .setMessage("Firestore Rules, इंटरनेट और अकाउंट अनुमति जाँचें।")
                        .setPositiveButton("ठीक है", null).show()
                    return@addOnCompleteListener
                }
                val rows = task.result.documents
                if (rows.isEmpty()) {
                    AlertDialog.Builder(this).setTitle("मेरी सहायता रिपोर्ट")
                        .setMessage("अभी आपने कोई रिपोर्ट नहीं भेजी है। पुरानी Realtime Database रिपोर्टें अभी वहीं सुरक्षित हैं।")
                        .setPositiveButton("ठीक है", null).show()
                    return@addOnCompleteListener
                }
                val labels = rows.map { doc ->
                    val statusValue = doc.getString("status") ?: "Pending"
                    val dateValue = doc.getLong("createdAt") ?: 0L
                    val date = if (dateValue > 0L) DateFormat.getDateTimeInstance().format(Date(dateValue)) else "समय उपलब्ध नहीं"
                    val state = when (statusValue.lowercase()) {
                        "answered", "replied", "resolved", "solved" -> "जवाब मिल गया"
                        "closed" -> "बंद"
                        "in_progress" -> "जाँच जारी"
                        else -> "जाँच जारी"
                    }
                    "$state • $date"
                }
                AlertDialog.Builder(this).setTitle("मेरी सहायता रिपोर्ट")
                    .setItems(labels.toTypedArray()) { _, index ->
                        val doc = rows[index]
                        val message = doc.getString("message") ?: ""
                        val reply = doc.getString("adminReply") ?: ""
                        val statusValue = doc.getString("status") ?: "Pending"
                        val dateValue = doc.getLong("createdAt") ?: 0L
                        val date = if (dateValue > 0L) DateFormat.getDateTimeInstance().format(Date(dateValue)) else "समय उपलब्ध नहीं"
                        val statusLabel = when (statusValue.lowercase()) {
                            "answered", "replied", "resolved", "solved" -> "जवाब दिया गया"
                            "closed" -> "बंद"
                            else -> "जाँच जारी"
                        }
                        val detail = "तारीख: $date\\nस्थिति: $statusLabel\\nPriority: ${doc.getString("priority") ?: "Medium"}\\n\\nआपकी रिपोर्ट:\\n$message\\n\\nसहायता टीम का जवाब:\\n" +
                            if (reply.isBlank()) "अभी जवाब नहीं आया है।" else reply
                        AlertDialog.Builder(this).setTitle("रिपोर्ट का विवरण")
                            .setMessage(detail).setPositiveButton("ठीक है", null).show()
                    }.setNegativeButton("बंद करें", null).show()
            }
    }

    private fun showSupportAdminPanel() {
        val user = firebaseAuth.currentUser
        if (user == null || user.uid != "YbAdMPt1pYP74CzKCSNnCmmyTG73") {
            AlertDialog.Builder(this)
                .setTitle("Admin अनुमति नहीं")
                .setMessage("यह पैनल केवल अधिकृत BLACKAI Support Admin अकाउंट के लिए उपलब्ध है।")
                .setPositiveButton("ठीक है", null).show()
            return
        }

        val loading = AlertDialog.Builder(this)
            .setTitle("BLACKAI Admin Panel")
            .setMessage("सहायता रिपोर्ट लोड हो रही हैं…")
            .setNegativeButton("बंद करें", null).create()
        loading.show()

        FirebaseFirestore.getInstance().collection("supportTickets")
            .orderBy("createdAt", Query.Direction.DESCENDING)
            .limit(50).get()
            .addOnCompleteListener(this) { task ->
                if (!loading.isShowing) return@addOnCompleteListener
                loading.dismiss()
                if (!task.isSuccessful) {
                    AlertDialog.Builder(this).setTitle("रिपोर्ट लोड नहीं हुईं")
                        .setMessage("Firestore Admin Rules, इंटरनेट और Admin UID जाँचें।")
                        .setPositiveButton("ठीक है", null).show()
                    return@addOnCompleteListener
                }
                val docs = task.result.documents
                if (docs.isEmpty()) {
                    AlertDialog.Builder(this).setTitle("BLACKAI Admin Panel")
                        .setMessage("अभी कोई सहायता रिपोर्ट उपलब्ध नहीं है।")
                        .setPositiveButton("ठीक है", null).show()
                    return@addOnCompleteListener
                }
                val labels = docs.map { doc ->
                    val status = doc.getString("status") ?: "Pending"
                    val dateMs = doc.getLong("createdAt") ?: 0L
                    val date = if (dateMs > 0L) DateFormat.getDateTimeInstance().format(Date(dateMs)) else "समय नहीं"
                    val preview = (doc.getString("message") ?: "").replace(Regex("\\s+"), " ").take(55)
                    "$status • $date\\n$preview"
                }
                AlertDialog.Builder(this).setTitle("Admin Panel — रिपोर्ट (${docs.size})")
                    .setItems(labels.toTypedArray()) { _, index ->
                        val doc = docs[index]
                        val userId = doc.getString("userId") ?: ""
                        val message = doc.getString("message") ?: ""
                        val replyInput = android.widget.EditText(this).apply {
                            hint = "यूज़र को जवाब लिखें (अधिकतम 2000 अक्षर)"
                            setText(doc.getString("adminReply") ?: "")
                            minLines = 3
                            maxLines = 6
                            gravity = android.view.Gravity.TOP
                        }
                        val statuses = arrayOf("Pending", "In Progress", "Solved", "Closed")
                        var selectedStatus = doc.getString("status") ?: "Pending"
                        if (selectedStatus !in statuses) selectedStatus = "Pending"
                        val statusButton = Button(this).apply {
                            text = "स्थिति: $selectedStatus"
                            setOnClickListener {
                                AlertDialog.Builder(this@MainActivity)
                                    .setTitle("रिपोर्ट की स्थिति चुनें")
                                    .setSingleChoiceItems(statuses, statuses.indexOf(selectedStatus)) { dialog, which ->
                                        selectedStatus = statuses[which]
                                        text = "स्थिति: $selectedStatus"
                                        dialog.dismiss()
                                    }.setNegativeButton("रद्द करें", null).show()
                            }
                        }
                        val panel = LinearLayout(this).apply {
                            orientation = LinearLayout.VERTICAL
                            setPadding(32, 8, 32, 0)
                            addView(TextView(this@MainActivity).apply {
                                text = "यूज़र ID: $userId\\n\\nरिपोर्ट:\\n$message"
                                textSize = 14f
                            })
                            addView(statusButton)
                            addView(replyInput)
                        }
                        val editDialog = AlertDialog.Builder(this)
                            .setTitle("रिपोर्ट का जवाब")
                            .setView(panel)
                            .setNegativeButton("रद्द करें", null)
                            .setPositiveButton("अपडेट करें", null)
                            .create()
                        editDialog.setOnShowListener {
                            editDialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                                val reply = replyInput.text.toString().trim()
                                if (reply.length > 2000) {
                                    replyInput.error = "जवाब 2000 अक्षरों से छोटा रखें"
                                    return@setOnClickListener
                                }
                                editDialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = false
                                val update = mapOf(
                                    "status" to selectedStatus,
                                    "adminReply" to reply,
                                    "adminReplyAt" to System.currentTimeMillis()
                                )
                                FirebaseFirestore.getInstance().collection("supportTickets")
                                    .document(doc.id).update(update)
                                    .addOnSuccessListener {
                                        Toast.makeText(this, "रिपोर्ट अपडेट हो गई।", Toast.LENGTH_LONG).show()
                                        editDialog.dismiss()
                                        showSupportAdminPanel()
                                    }
                                    .addOnFailureListener { error ->
                                        editDialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = true
                                        Toast.makeText(this, "अपडेट नहीं हुआ: ${error.localizedMessage ?: "अनुमति या नेटवर्क समस्या"}", Toast.LENGTH_LONG).show()
                                    }
                            }
                        }
                        editDialog.show()
                    }.setNegativeButton("बंद करें", null).show()
            }
    }

    private fun emergencyPrefs() = getSharedPreferences("blackai_emergency", MODE_PRIVATE)

    private fun logEmergencyAction(action: String) {
        val p = emergencyPrefs()
        val old = p.getString("history", "") ?: ""
        val entry = "${System.currentTimeMillis()}|$action"
        val updated = (listOf(entry) + old.split("\\n").filter { it.isNotBlank() }).take(50).joinToString("\\n")
        p.edit().putString("history", updated).apply()
    }

    private fun confirmEmergencyDial() {
        AlertDialog.Builder(this)
            .setTitle("112 आपातकालीन सहायता")
            .setMessage("केवल वास्तविक आपातकाल में आगे बढ़ें। अगली स्क्रीन में कॉल करने से पहले नंबर और स्थिति जाँचें। BLACKAI कॉल अपने आप नहीं करेगा।")
            .setNegativeButton("रद्द करें", null)
            .setPositiveButton("कॉल स्क्रीन खोलें") { _, _ ->
                logEmergencyAction("112 कॉल स्क्रीन खोली")
                try { startActivity(Intent(Intent.ACTION_DIAL, Uri.parse("tel:112"))) }
                catch (_: Exception) { Toast.makeText(this, "कॉल स्क्रीन उपलब्ध नहीं है।", Toast.LENGTH_LONG).show() }
            }.show()
    }

    private fun addTrustedContact() {
        val nameInput = android.widget.EditText(this).apply { hint = "नाम" }
        val phoneInput = android.widget.EditText(this).apply {
            hint = "मोबाइल नंबर"
            inputType = android.text.InputType.TYPE_CLASS_PHONE
        }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 8, 32, 0)
            addView(nameInput)
            addView(phoneInput)
        }
        AlertDialog.Builder(this).setTitle("भरोसेमंद संपर्क जोड़ें")
            .setView(panel)
            .setMessage("अधिकतम 5 संपर्क। नंबर सही होने की पुष्टि करें।")
            .setNegativeButton("रद्द करें", null)
            .setPositiveButton("सेव करें") { _, _ ->
                val name = nameInput.text.toString().trim()
                val phone = phoneInput.text.toString().trim()
                val digits = phone.filter { it.isDigit() }
                if (name.isBlank() || digits.length !in 10..13) {
                    Toast.makeText(this, "नाम और सही मोबाइल नंबर भरें।", Toast.LENGTH_LONG).show()
                } else {
                    val arr = org.json.JSONArray(emergencyPrefs().getString("contacts", "[]"))
                    if (arr.length() >= 5) {
                        Toast.makeText(this, "अधिकतम 5 संपर्क सेव किए जा सकते हैं।", Toast.LENGTH_LONG).show()
                    } else {
                        arr.put(JSONObject().put("name", name).put("phone", phone))
                        emergencyPrefs().edit().putString("contacts", arr.toString()).apply()
                        Toast.makeText(this, "संपर्क इस फोन में सेव हो गया।", Toast.LENGTH_LONG).show()
                    }
                }
            }.show()
    }

    private fun showTrustedContacts() {
        val arr = org.json.JSONArray(emergencyPrefs().getString("contacts", "[]"))
        if (arr.length() == 0) {
            AlertDialog.Builder(this).setMessage("अभी कोई भरोसेमंद संपर्क सेव नहीं है।").setPositiveButton("ठीक है", null).show()
            return
        }
        val lines = (0 until arr.length()).map { i ->
            val item = arr.getJSONObject(i)
            "${i + 1}. ${item.optString("name")} — ${item.optString("phone")}"
        }
        AlertDialog.Builder(this).setTitle("भरोसेमंद संपर्क")
            .setItems(lines.toTypedArray()) { _, which ->
                val item = arr.getJSONObject(which)
                AlertDialog.Builder(this).setTitle(item.optString("name"))
                    .setMessage(item.optString("phone"))
                    .setNegativeButton("बंद करें", null)
                    .setPositiveButton("हटाएँ") { _, _ ->
                        val updated = org.json.JSONArray()
                        for (i in 0 until arr.length()) if (i != which) updated.put(arr.get(i))
                        emergencyPrefs().edit().putString("contacts", updated.toString()).apply()
                        Toast.makeText(this, "संपर्क हटा दिया गया।", Toast.LENGTH_SHORT).show()
                    }.show()
            }.setNegativeButton("बंद करें", null).show()
    }

    private fun callTrustedContact() {
        val arr = org.json.JSONArray(emergencyPrefs().getString("contacts", "[]"))
        if (arr.length() == 0) {
            Toast.makeText(this, "पहले Trusted Contact जोड़ें।", Toast.LENGTH_LONG).show()
            return
        }
        val labels = (0 until arr.length()).map { i ->
            val item = arr.getJSONObject(i)
            "${item.optString("name")} — ${item.optString("phone")}"
        }
        AlertDialog.Builder(this)
            .setTitle("किस Trusted Contact को कॉल करना है?")
            .setItems(labels.toTypedArray()) { _, which ->
                val item = arr.getJSONObject(which)
                val phone = item.optString("phone").trim()
                if (phone.isBlank()) {
                    Toast.makeText(this, "इस संपर्क का नंबर उपलब्ध नहीं है।", Toast.LENGTH_LONG).show()
                    return@setItems
                }
                AlertDialog.Builder(this)
                    .setTitle("कॉल की पुष्टि")
                    .setMessage("${item.optString("name")} को फोन के Dialer में खोलें? कॉल शुरू करने के लिए आपको स्वयं Call दबाना होगा।")
                    .setNegativeButton("रद्द करें", null)
                    .setPositiveButton("Dialer खोलें") { _, _ ->
                        logEmergencyAction("Trusted Contact के लिए Dialer खोला")
                        try {
                            startActivity(Intent(Intent.ACTION_DIAL, Uri.parse("tel:${Uri.encode(phone)}")))
                        } catch (_: Exception) {
                            Toast.makeText(this, "Dialer उपलब्ध नहीं है।", Toast.LENGTH_LONG).show()
                        }
                    }.show()
            }
            .setNegativeButton("बंद करें", null)
            .show()
    }

    private val emergencyLocationPermissionRequest = 72

    private fun prepareEmergencySmsWithLocation() {
        val arr = org.json.JSONArray(emergencyPrefs().getString("contacts", "[]"))
        if (arr.length() == 0) { Toast.makeText(this, "पहले भरोसेमंद संपर्क जोड़ें।", Toast.LENGTH_LONG).show(); return }
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED &&
            checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION), emergencyLocationPermissionRequest)
            return
        }
        fetchLocationForEmergencySms()
    }

    @Suppress("MissingPermission")
    private fun fetchLocationForEmergencySms() {
        val manager = getSystemService(LOCATION_SERVICE) as LocationManager
        val provider = when { manager.isProviderEnabled(LocationManager.GPS_PROVIDER) -> LocationManager.GPS_PROVIDER; manager.isProviderEnabled(LocationManager.NETWORK_PROVIDER) -> LocationManager.NETWORK_PROVIDER; else -> null }
        if (provider == null) { askToContinueWithoutLocation("फोन की Location setting बंद है।"); return }
        Toast.makeText(this, "आपकी अनुमति से वर्तमान लोकेशन ली जा रही है…", Toast.LENGTH_SHORT).show()
        if (Build.VERSION.SDK_INT >= 30) {
            manager.getCurrentLocation(provider, null, mainExecutor) { location -> if (location != null) openEmergencySmsComposer(location) else askToContinueWithoutLocation("अभी लोकेशन नहीं मिल सकी।") }
        } else {
            val listener = object : LocationListener {
                override fun onLocationChanged(location: Location) { manager.removeUpdates(this); openEmergencySmsComposer(location) }
                @Deprecated("Deprecated by Android") override fun onStatusChanged(providerName: String?, statusCode: Int, extras: Bundle?) {}
                override fun onProviderEnabled(providerName: String) {}
                override fun onProviderDisabled(providerName: String) { manager.removeUpdates(this); askToContinueWithoutLocation("Location provider बंद हो गया।") }
            }
            try { manager.requestSingleUpdate(provider, listener, Looper.getMainLooper()) } catch (_: Exception) { askToContinueWithoutLocation("लोकेशन प्राप्त नहीं हो सकी।") }
        }
    }

    private fun askToContinueWithoutLocation(reason: String) {
        AlertDialog.Builder(this).setTitle("लोकेशन उपलब्ध नहीं").setMessage("$reason क्या आप बिना लोकेशन के SMS तैयार करना चाहते हैं?")
            .setNegativeButton("रद्द करें", null).setPositiveButton("बिना लोकेशन जारी रखें") { _, _ -> openEmergencySmsComposer(null) }.show()
    }

    private fun openEmergencySmsComposer(location: Location?) {
        val arr = org.json.JSONArray(emergencyPrefs().getString("contacts", "[]"))
        val numbers = (0 until arr.length()).map { arr.getJSONObject(it).optString("phone") }.filter { it.isNotBlank() }
        if (numbers.isEmpty()) { Toast.makeText(this, "संपर्क नंबर उपलब्ध नहीं हैं।", Toast.LENGTH_LONG).show(); return }
        val time = DateFormat.getDateTimeInstance().format(Date())
        val locationLine = if (location != null) "\nमेरी वर्तमान लोकेशन: https://maps.google.com/?q=${location.latitude},${location.longitude}" else ""
        val message = "BLACKAI Emergency Alert: मुझे सहायता की आवश्यकता है। कृपया मुझसे संपर्क करें। समय: $time.$locationLine\nयह लोकेशन एक बार अभी प्राप्त की गई है; यह Live Tracking नहीं है।"
        AlertDialog.Builder(this).setTitle("Emergency SMS जाँचें")
            .setMessage("SMS ऐप खुलेगा। प्राप्तकर्ता और संदेश जाँचकर आप स्वयं Send दबाएँगे। BLACKAI अपने आप SMS नहीं भेजेगा।")
            .setNegativeButton("रद्द करें", null).setPositiveButton("SMS ऐप खोलें") { _, _ ->
                logEmergencyAction(if (location != null) "लोकेशन सहित SMS composer खोला" else "बिना लोकेशन SMS composer खोला")
                val intent = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:" + numbers.joinToString(";"))).putExtra("sms_body", message)
                try { startActivity(intent) } catch (_: Exception) { Toast.makeText(this, "SMS ऐप उपलब्ध नहीं है।", Toast.LENGTH_LONG).show() }
            }.show()
    }
    private fun prepareEmergencySms() {
        val arr = org.json.JSONArray(emergencyPrefs().getString("contacts", "[]"))
        if (arr.length() == 0) {
            Toast.makeText(this, "पहले भरोसेमंद संपर्क जोड़ें।", Toast.LENGTH_LONG).show()
            return
        }
        val numbers = (0 until arr.length()).map { arr.getJSONObject(it).optString("phone") }
        val body = "मुझे सहायता की आवश्यकता है। कृपया मुझसे संपर्क करें। यह संदेश BLACKAI से स्वयं जाँचकर भेजा जा रहा है।"
        AlertDialog.Builder(this).setTitle("SMS तैयार करें")
            .setMessage("संदेश आपके SMS ऐप में खुलेगा। भेजने से पहले प्राप्तकर्ता और संदेश जाँचें। BLACKAI इसे अपने आप नहीं भेजेगा।")
            .setNegativeButton("रद्द करें", null)
            .setPositiveButton("SMS ऐप खोलें") { _, _ ->
                logEmergencyAction("संपर्कों के लिए SMS composer खोला")
                val uri = Uri.parse("smsto:" + numbers.joinToString(";"))
                val intent = Intent(Intent.ACTION_SENDTO, uri).putExtra("sms_body", body)
                try { startActivity(intent) }
                catch (_: Exception) { Toast.makeText(this, "SMS ऐप उपलब्ध नहीं है।", Toast.LENGTH_LONG).show() }
            }.show()
    }

    private fun startSosCountdown() {
        if (sosCountdown != null) {
            Toast.makeText(this, "SOS Countdown पहले से चल रहा है।", Toast.LENGTH_SHORT).show()
            return
        }
        val countdownText = TextView(this).apply {
            text = "15 सेकंड में SOS विकल्प खुलेगा।\nगलत अलर्ट हो तो नीचे रद्द करें।"
            textSize = 18f
            setTextColor(Color.WHITE)
            setPadding(36, 28, 36, 28)
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("BLACKAI — SOS Countdown")
            .setView(countdownText)
            .setNegativeButton("मैं सुरक्षित हूँ — रद्द करें") { _, _ ->
                sosCountdown?.cancel()
                sosCountdown = null
                logEmergencyAction("SOS Countdown उपयोगकर्ता ने रद्द किया")
                Toast.makeText(this, "SOS Countdown रद्द हुआ। कोई संदेश या कॉल नहीं भेजी गई।", Toast.LENGTH_LONG).show()
            }
            .create()
        dialog.setCancelable(false)
        dialog.setCanceledOnTouchOutside(false)
        dialog.show()
        sosCountdownDialog = dialog
        logEmergencyAction("15 सेकंड SOS Countdown शुरू")
        sosCountdown = object : CountDownTimer(15000L, 1000L) {
            override fun onTick(millisUntilFinished: Long) {
                val seconds = ((millisUntilFinished + 999L) / 1000L).toInt()
                countdownText.text = "$seconds सेकंड में SOS विकल्प खुलेगा।\\nगलत अलर्ट हो तो अभी रद्द करें।"
            }
            override fun onFinish() {
                sosCountdown = null
                sosCountdownDialog = null
                if (dialog.isShowing) dialog.dismiss()
                logEmergencyAction("SOS Countdown पूरा; Emergency SMS पुष्टि स्क्रीन खोली")
                if (!isFinishing && !isDestroyed) confirmEmergencyAlert()
            }
        }.start()
    }

    private fun showShakeAlertInfo() {
        AlertDialog.Builder(this)
            .setTitle("📳 Shake Alert")
            .setMessage("Shake Alert केवल ऐप खुले और स्क्रीन पर होने के दौरान काम करता है। तेज़ shake पर पुष्टि स्क्रीन खुलेगी; BLACKAI अपने आप कॉल या SMS नहीं भेजेगा।")
            .setPositiveButton("समझ गया", null)
            .show()
    }

    private fun showShakeAlertConfirmation() {
        if (isFinishing || isDestroyed) return
        AlertDialog.Builder(this)
            .setTitle("BLACKAI — Shake Alert")
            .setMessage("फोन में तेज़ हलचल महसूस हुई। क्या आपको सहायता चाहिए? यह गलती से भी हो सकता है।")
            .setNegativeButton("नहीं, रद्द करें") { _, _ ->
                logEmergencyAction("Shake Alert रद्द किया")
            }
            .setPositiveButton("हाँ — SOS विकल्प खोलें") { _, _ ->
                logEmergencyAction("Shake Alert की पुष्टि; SOS विकल्प खोला")
                confirmEmergencyAlert()
            }
            .setOnCancelListener { logEmergencyAction("Shake Alert स्क्रीन बंद की") }
            .show()
    }

    private fun showDangerSignalSummary() {
        val prefs = historyPrefs()
        val message = "Motion संकेत: ${prefs.getInt("signal_count", 0)}\n" +
            "Voice संकेत: ${prefs.getInt("voice_signal_count", 0)}\n\n" +
            "यह अभी AI-आधारित खतरे की पहचान नहीं है। ये केवल सेंसर के प्रयोगात्मक संकेत हैं; गलत पहचान संभव है और इनसे किसी खतरे की पुष्टि नहीं होती।"
        AlertDialog.Builder(this).setTitle("BLACKAI — Danger Signals")
            .setMessage(message).setPositiveButton("ठीक है", null).show()
    }

    private fun confirmEmergencyAlert() {
        val arr = org.json.JSONArray(emergencyPrefs().getString("contacts", "[]"))
        if (arr.length() == 0) {
            AlertDialog.Builder(this).setTitle("भरोसेमंद संपर्क नहीं मिले")
                .setMessage("Emergency Alert तैयार करने से पहले अपने भरोसेमंद संपर्क जोड़ें।")
                .setPositiveButton("संपर्क जोड़ें") { _, _ -> addTrustedContact() }
                .setNegativeButton("बंद करें", null).show()
            return
        }
        val numbers = (0 until arr.length()).map { arr.getJSONObject(it).optString("phone") }
            .filter { it.isNotBlank() }
        if (numbers.isEmpty()) {
            Toast.makeText(this, "संपर्क नंबर उपलब्ध नहीं हैं।", Toast.LENGTH_LONG).show()
            return
        }
        val time = DateFormat.getDateTimeInstance().format(Date())
        val message = "BLACKAI Emergency Alert: मुझे सहायता की आवश्यकता है। कृपया जल्द मुझसे संपर्क करें। समय: $time। यदि तत्काल खतरा है तो स्थानीय आपातकालीन सेवा 112 से संपर्क करें।"
        AlertDialog.Builder(this)
            .setTitle("🚨 Emergency Alert")
            .setMessage("यह संदेश आपके SMS ऐप में तैयार होगा। प्राप्तकर्ता और संदेश जाँचकर आप स्वयं Send दबाएँगे। BLACKAI अपने आप SMS या कॉल नहीं करेगा। वर्तमान लोकेशन इसमें शामिल नहीं है; उसे अलग से साझा कर सकते हैं।")
            .setNegativeButton("रद्द करें", null)
            .setPositiveButton("SMS तैयार करें") { _, _ ->
                logEmergencyAction("Emergency Alert SMS composer खोला")
                val intent = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:" + numbers.joinToString(";")))
                    .putExtra("sms_body", message)
                try { startActivity(intent) }
                catch (_: Exception) { Toast.makeText(this, "SMS ऐप उपलब्ध नहीं है।", Toast.LENGTH_LONG).show() }
            }.show()
    }

    private fun showSafetyChecklist() {
        val items = arrayOf(
            "फोन में पर्याप्त बैटरी है",
            "किसी भरोसेमंद व्यक्ति को अपनी योजना बताई है",
            "आवश्यक संपर्क नंबर उपलब्ध हैं",
            "यात्रा/मुलाकात का स्थान और वापसी योजना साझा है",
            "फोन की लोकेशन सेटिंग अपनी इच्छा से जाँची है"
        )
        val checks = items.map { android.widget.CheckBox(this).apply { text = it } }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 8, 24, 8)
            checks.forEach { addView(it) }
        }
        AlertDialog.Builder(this).setTitle("व्यक्तिगत सुरक्षा चेकलिस्ट")
            .setView(panel).setNegativeButton("बंद करें", null)
            .setPositiveButton("पूरा करें") { _, _ ->
                val done = checks.count { it.isChecked }
                logEmergencyAction("सुरक्षा चेकलिस्ट: $done/${items.size} पूरे")
                Toast.makeText(this, "$done में से ${items.size} बिंदु पूरे।", Toast.LENGTH_LONG).show()
            }.show()
    }

    private fun showEmergencyHistory() {
        val raw = emergencyPrefs().getString("history", "") ?: ""
        val lines = raw.split("\\n").filter { it.isNotBlank() }.map { row ->
            val p = row.split("|", limit = 2)
            val whenText = p.firstOrNull()?.toLongOrNull()?.let { DateFormat.getDateTimeInstance().format(Date(it)) } ?: "समय अज्ञात"
            "$whenText — ${p.getOrElse(1) { "गतिविधि" }}"
        }
        AlertDialog.Builder(this).setTitle("आपातकालीन गतिविधि इतिहास")
            .setMessage(if (lines.isEmpty()) "अभी कोई गतिविधि दर्ज नहीं है।" else lines.joinToString("\\n"))
            .setPositiveButton("ठीक है", null).show()
    }


    /**
     * Quick, user-controlled entry point for the safety tools already present in BLACKAI.
     * This screen does not send alerts, calls, or location automatically.
     */
    private fun showEmergencyControlCenter() {
        val user = firebaseAuth.currentUser
        val contacts = org.json.JSONArray(emergencyPrefs().getString("contacts", "[]"))
        val sensorPrefs = historyPrefs()
        val motionOn = isServiceRunning(MotionMonitorService::class.java)
        val voiceOn = isServiceRunning(VoiceMonitorService::class.java)
        val summary = "अकाउंट: ${if (user != null) "लॉगिन" else "लॉगिन नहीं"}\n" +
            "Motion Monitoring: ${if (motionOn) "चालू" else "बंद"}\n" +
            "Voice Detection: ${if (voiceOn) "चालू" else "बंद"}\n" +
            "भरोसेमंद संपर्क: ${contacts.length()}/5\n" +
            "Motion संकेत: ${sensorPrefs.getInt("signal_count", 0)}\n" +
            "Voice रिकॉर्ड: ${sensorPrefs.getInt("voice_signal_count", 0)}\n\n" +
            "सभी अलर्ट और शेयरिंग आपके बटन दबाने व पुष्टि करने पर ही होंगे। सेंसर संकेत आपातकाल की पुष्टि नहीं करते।"
        val actions = arrayOf(
            "112 कॉल स्क्रीन खोलें",
            "भरोसेमंद संपर्क देखें",
            "आपातकालीन SMS तैयार करें",
            "सुरक्षा चेकलिस्ट खोलें",
            "Recent Activity देखें"
        )
        AlertDialog.Builder(this)
            .setTitle("BLACKAI — Emergency Control Center")
            .setMessage(summary)
            .setItems(actions) { _, which ->
                when (which) {
                    0 -> confirmEmergencyDial()
                    1 -> showTrustedContacts()
                    2 -> prepareEmergencySms()
                    3 -> showSafetyChecklist()
                    4 -> showRecentActivity()
                }
            }
            .setNegativeButton("बंद करें", null)
            .show()
    }

    private fun isServiceRunning(serviceClass: Class<*>): Boolean {
        val manager = getSystemService(ACTIVITY_SERVICE) as ActivityManager
        return manager.getRunningServices(Int.MAX_VALUE).any {
            it.service.className == serviceClass.name
        }
    }

    /**
     * Combines locally stored emergency, motion and voice events into a time-sorted view.
     * No ordinary recognized speech or live audio is added here.
     */
    private fun showRecentActivity() {
        val events = mutableListOf<Pair<Long, String>>()
        fun addRows(raw: String, fallback: String) {
            raw.replace("\\\\n", "\n").split("\n").filter { it.isNotBlank() }.forEach { row ->
                val parts = row.split("|", limit = 2)
                val time = parts.firstOrNull()?.toLongOrNull() ?: return@forEach
                val label = parts.getOrElse(1) { fallback }.take(180)
                events.add(time to label)
            }
        }

        val emergencyRaw = emergencyPrefs().getString("history", "") ?: ""
        addRows(emergencyRaw, "सुरक्षा गतिविधि")

        val prefs = historyPrefs()
        addRows(prefs.getString("signal_history", "") ?: "", "Motion संकेत")
        addRows(prefs.getString("voice_signal_history", "") ?: "", "Voice संकेत")

        val lines = events.sortedByDescending { it.first }.take(30).map { (time, label) ->
            "${DateFormat.getDateTimeInstance().format(Date(time))} — $label"
        }
        AlertDialog.Builder(this)
            .setTitle("BLACKAI — Recent Activity")
            .setMessage(
                if (lines.isEmpty()) "अभी कोई हाल की गतिविधि दर्ज नहीं है।"
                else lines.joinToString("\n\n")
            )
            .setPositiveButton("ठीक है", null)
            .show()
    }

    private fun historyPrefs() = getSharedPreferences("blackai_sensor_log", MODE_PRIVATE)

    private fun buildHistoryText(): String {
        val prefs = historyPrefs()
        val motionCount = prefs.getInt("signal_count", 0)
        val motionLast = prefs.getString("last_signal", null)
        val motionTime = prefs.getLong("last_signal_time", 0L)
        val motionHistory = prefs.getString("signal_history", "") ?: ""
        val voiceCount = prefs.getInt("voice_signal_count", 0)
        val voiceLast = prefs.getString("voice_last_signal", null)
        val voiceTime = prefs.getLong("voice_last_signal_time", 0L)
        val voiceHistory = prefs.getString("voice_signal_history", "") ?: ""

        fun formatEntries(raw: String): String {
            val entries = raw.split("\n").filter { it.isNotBlank() }.map { entry ->
                val parts = entry.split("|", limit = 2)
                if (parts.size == 2) {
                    val formattedTime = parts[0].toLongOrNull()?.let {
                        DateFormat.getDateTimeInstance().format(Date(it))
                    } ?: "समय उपलब्ध नहीं"
                    "• $formattedTime — ${parts[1]}"
                } else entry
            }
            return if (entries.isEmpty()) "कोई रिकॉर्ड उपलब्ध नहीं।" else entries.joinToString("\n")
        }

        val motionSection = if (motionLast == null) {
            "Motion: अभी तक कोई संभावित सेंसर संकेत दर्ज नहीं हुआ।"
        } else {
            "Motion संकेत: $motionCount\nआखिरी संकेत: $motionLast\nसमय: ${DateFormat.getDateTimeInstance().format(Date(motionTime))}\nहाल के संकेत:\n${formatEntries(motionHistory)}"
        }
        val voiceSection = if (voiceLast == null) {
            "Voice: अभी तक कोई संभावित phrase match इतिहास में दर्ज नहीं हुआ।"
        } else {
            "Voice संभावित phrase match: $voiceCount\nआखिरी रिकॉर्ड: $voiceLast\nसमय: ${DateFormat.getDateTimeInstance().format(Date(voiceTime))}\nहाल के रिकॉर्ड:\n${formatEntries(voiceHistory)}"
        }
        return "$motionSection\n\n$voiceSection\n\nनोट: ये प्रयोगात्मक संकेत हैं; गलत पहचान संभव है। सामान्य पहचाने गए शब्द इतिहास में सेव नहीं होते।"
    }

    private fun refreshSignalLog() { signalLog.text = buildHistoryText() }

    private fun refreshDashboard() {
        val manager = getSystemService(ACTIVITY_SERVICE) as ActivityManager
        val running = manager.getRunningServices(Int.MAX_VALUE).map { it.service.className }.toSet()
        val motionOn = MotionMonitorService::class.java.name in running
        val voiceOn = VoiceMonitorService::class.java.name in running
        val yamnetOn = YamnetSceneMonitorService::class.java.name in running
        val prefs = historyPrefs()
        val motionCount = prefs.getInt("signal_count", 0)
        val voiceCount = prefs.getInt("voice_signal_count", 0)
        val motionTime = prefs.getLong("last_signal_time", 0L)
        val voiceTime = prefs.getLong("voice_last_signal_time", 0L)
        val yamnetPrefs = getSharedPreferences("blackai_sensor_log", MODE_PRIVATE)
        val yamnetCategory = yamnetPrefs.getString("yamnet_last_category", "अभी कोई अनुमान नहीं") ?: "अभी कोई अनुमान नहीं"
        val yamnetExplanation = yamnetPrefs.getString("yamnet_last_explanation", "") ?: ""
        val yamnetTime = yamnetPrefs.getLong("yamnet_last_time", 0L)
        fun timeLabel(time: Long): String =
            if (time > 0L) DateFormat.getDateTimeInstance().format(Date(time)) else "अभी कोई रिकॉर्ड नहीं"
        dashboard.text = "Voice Detection: ${if (voiceOn) "चालू" else "बंद"}\\n" +
            "Motion Monitoring: ${if (motionOn) "चालू" else "बंद"}\\n" +
            "YAMNet Audio Check: ${if (yamnetOn) "चालू" else "बंद"}\\n" +
            "YAMNet आखिरी अनुमान: $yamnetCategory\\n" +
            "${if (yamnetExplanation.isNotBlank()) yamnetExplanation + "\\n" else ""}" +
            "YAMNet समय: ${timeLabel(yamnetTime)}\\n\\n" +
            "Voice History: $voiceCount रिकॉर्ड\\nआखिरी Voice रिकॉर्ड: ${timeLabel(voiceTime)}\\n\\n" +
            "Motion History: $motionCount रिकॉर्ड\\nआखिरी Motion संकेत: ${timeLabel(motionTime)}\\n\\n" +
            "नोट: ये अनुमान प्रयोगात्मक हैं; मीडिया-जैसी ध्वनि मिलने पर भी संभावित मदद के संकेत को अनदेखा न करें। चालू/बंद स्थिति Android service के आधार पर दिखाई जाती है।"
    }

    private fun createBackupFile() {
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/json"
            putExtra(Intent.EXTRA_TITLE, "BLACKAI-history-backup.json")
        }
        startActivityForResult(intent, createBackupRequest)
    }

    private fun chooseBackupFile() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/json"
        }
        startActivityForResult(intent, restoreBackupRequest)
    }

    private fun checkBackupReminder() {
        val prefs = historyPrefs()
        val now = System.currentTimeMillis()
        val lastBackup = prefs.getLong("last_backup_at", 0L)
        val snoozedUntil = prefs.getLong("backup_reminder_snoozed_until", 0L)
        val sevenDays = 7L * 24L * 60L * 60L * 1000L
        if (now - lastBackup >= sevenDays && now >= snoozedUntil) {
            AlertDialog.Builder(this)
                .setTitle("BLACKAI बैकअप रिमाइंडर")
                .setMessage("अपनी स्थानीय सेंसर हिस्ट्री का बैकअप Downloads में सुरक्षित रखें। ऐप uninstall करने पर स्थानीय हिस्ट्री मिट सकती है।")
                .setNegativeButton("बाद में") { _, _ ->
                    prefs.edit().putLong("backup_reminder_snoozed_until", now + 24L * 60L * 60L * 1000L).apply()
                }
                .setPositiveButton("अभी बैकअप बनाएँ") { _, _ -> createBackupFile() }
                .show()
        }
    }

    private fun writeBackup(uri: Uri) {
        val prefs = historyPrefs()
        val emergency = emergencyPrefs()
        val json = JSONObject().apply {
            put("format", "BLACKAI_SENSOR_HISTORY")
            put("version", 2)
            put("signal_count", prefs.getInt("signal_count", 0))
            put("last_signal", prefs.getString("last_signal", null) ?: JSONObject.NULL)
            put("last_signal_time", prefs.getLong("last_signal_time", 0L))
            put("signal_history", prefs.getString("signal_history", "") ?: "")
            put("voice_signal_count", prefs.getInt("voice_signal_count", 0))
            put("voice_last_signal", prefs.getString("voice_last_signal", null) ?: JSONObject.NULL)
            put("voice_last_signal_time", prefs.getLong("voice_last_signal_time", 0L))
            put("voice_signal_history", prefs.getString("voice_signal_history", "") ?: "")
            put("emergency_history", emergency.getString("history", "") ?: "")
            put("trusted_contacts", emergency.getString("contacts", "[]") ?: "[]")
            put("backup_created_at", System.currentTimeMillis())
        }
        contentResolver.openOutputStream(uri)?.bufferedWriter(Charsets.UTF_8)?.use {
            it.write(json.toString(2))
        } ?: throw IllegalStateException("फ़ाइल नहीं खुल सकी")
        historyPrefs().edit().putLong("last_backup_at", System.currentTimeMillis()).remove("backup_reminder_snoozed_until").apply()
        Toast.makeText(this, "BLACKAI बैकअप सेव हो गया। इसमें सुरक्षा इतिहास और भरोसेमंद संपर्क भी शामिल हैं। फ़ाइल निजी रखें।", Toast.LENGTH_LONG).show()
    }

    private fun restoreBackup(uri: Uri) {
        val jsonText = contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use {
            it.readText()
        } ?: throw IllegalStateException("बैकअप फ़ाइल नहीं पढ़ी जा सकी")
        val json = JSONObject(jsonText)
        require(json.optString("format") == "BLACKAI_SENSOR_HISTORY") { "यह BLACKAI का मान्य बैकअप नहीं है" }
        val backupVersion = json.optInt("version", -1)
        require(backupVersion in 1..2) { "बैकअप वर्जन समर्थित नहीं है" }
        val count = json.getInt("signal_count")
        val lastValue = json.opt("last_signal")
        val last = if (lastValue == null || lastValue == JSONObject.NULL) null else lastValue.toString()
        val time = json.getLong("last_signal_time")
        val history = json.getString("signal_history")
        val voiceCount = json.optInt("voice_signal_count", 0)
        val voiceLastValue = json.opt("voice_last_signal")
        val voiceLast = if (voiceLastValue == null || voiceLastValue == JSONObject.NULL) null else voiceLastValue.toString()
        val voiceTime = json.optLong("voice_last_signal_time", 0L)
        val voiceHistory = json.optString("voice_signal_history", "")
        require(count >= 0 && time >= 0L && voiceCount >= 0 && voiceTime >= 0L) { "बैकअप डेटा सही नहीं है" }
        historyPrefs().edit()
            .putInt("signal_count", count)
            .putString("last_signal", last)
            .putLong("last_signal_time", time)
            .putString("signal_history", history)
            .putInt("voice_signal_count", voiceCount)
            .putString("voice_last_signal", voiceLast)
            .putLong("voice_last_signal_time", voiceTime)
            .putString("voice_signal_history", voiceHistory)
            .apply()
        if (backupVersion >= 2) {
            val contactsText = json.optString("trusted_contacts", "[]")
            val contacts = org.json.JSONArray(contactsText)
            require(contacts.length() <= 5) { "बैकअप में भरोसेमंद संपर्कों की सीमा से अधिक डेटा है" }
            for (i in 0 until contacts.length()) {
                val item = contacts.getJSONObject(i)
                require(item.optString("name").isNotBlank()) { "संपर्क का नाम सही नहीं है" }
                val digits = item.optString("phone").filter { it.isDigit() }
                require(digits.length in 10..13) { "संपर्क नंबर सही नहीं है" }
            }
            emergencyPrefs().edit()
                .putString("history", json.optString("emergency_history", ""))
                .putString("contacts", contacts.toString())
                .apply()
        }
        refreshSignalLog()
        Toast.makeText(this, if (backupVersion >= 2) "BLACKAI हिस्ट्री और भरोसेमंद संपर्क Restore हो गए। कृपया नंबर जाँच लें।" else "पुरानी BLACKAI हिस्ट्री वापस आ गई।", Toast.LENGTH_LONG).show()
    }

    @Deprecated("Uses the Android document picker for broad device compatibility")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        try {
            when (requestCode) {
                createBackupRequest -> writeBackup(uri)
                restoreBackupRequest -> AlertDialog.Builder(this)
                    .setTitle("पुरानी हिस्ट्री वापस लाएँ?")
                    .setMessage("इससे स्थानीय सेंसर/सुरक्षा इतिहास और (यदि बैकअप v2 है) भरोसेमंद संपर्क चुनी गई फ़ाइल से बदल सकते हैं। Restore के बाद संपर्क नंबर जाँचें।")
                    .setNegativeButton("रद्द करें", null)
                    .setPositiveButton("Restore करें") { _, _ ->
                        try { restoreBackup(uri) }
                        catch (e: Exception) {
                            Toast.makeText(this, "Restore नहीं हुआ: ${e.message ?: "फ़ाइल में समस्या"}", Toast.LENGTH_LONG).show()
                        }
                    }.show()
            }
        } catch (e: Exception) {
            Toast.makeText(this, "काम पूरा नहीं हुआ: ${e.message ?: "फ़ाइल में समस्या"}", Toast.LENGTH_LONG).show()
        }
    }

    private fun exportHistory() {
        val text = "BLACKAI — स्थानीय सेंसर इतिहास\nसमय: ${DateFormat.getDateTimeInstance().format(Date())}\n\n${buildHistoryText()}\n\nनोट: ये केवल प्रयोगात्मक सेंसर संकेत हैं, किसी घटना या अपराध की पुष्टि नहीं।"
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "BLACKAI Sensor History")
            putExtra(Intent.EXTRA_TEXT, text)
        }
        startActivity(Intent.createChooser(shareIntent, "इतिहास साझा करने के लिए ऐप चुनें"))
    }

    private fun confirmClearHistory() {
        AlertDialog.Builder(this)
            .setTitle("इतिहास मिटाएँ?")
            .setMessage("इस ऐप में सेव पूरा स्थानीय सेंसर इतिहास मिट जाएगा। यह वापस नहीं मिलेगा। पहले बैकअप सुरक्षित कर लें।")
            .setNegativeButton("रद्द करें", null)
            .setPositiveButton("इतिहास मिटाएँ") { _, _ ->
                historyPrefs().edit().remove("signal_count").remove("last_signal")
                    .remove("last_signal_time").remove("signal_history")
                    .remove("voice_signal_count").remove("voice_last_signal")
                    .remove("voice_last_signal_time").remove("voice_signal_history").apply()
                refreshSignalLog()
                status.text = "स्थानीय सेंसर इतिहास मिटा दिया गया। Monitoring की स्थिति नहीं बदली।"
            }.show()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 90 && grantResults.isNotEmpty() && grantResults.all { it == PackageManager.PERMISSION_GRANTED }) {
            setupHandsFreeSos()
        }
        if (requestCode == 41 && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) startMonitoring()
        else if (requestCode == voicePermissionRequest && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) startVoiceMonitoring()
        else if (requestCode == 62 && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) startYamnetSceneMonitoring()
        else if (requestCode == 73 && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            val index = pendingLiveContactIndex
            if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED && checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION), liveLocationPermissionRequest)
            } else {
                pendingLiveContactIndex = -1
                if (index >= 0) beginLiveLocationSharing(index)
            }
        }
        else if (requestCode == 73) {
            pendingLiveContactIndex = -1
            Toast.makeText(this, "Live Location के लिए स्थायी नोटिफिकेशन अनुमति जरूरी है।", Toast.LENGTH_LONG).show()
        }
        else if (requestCode == liveLocationPermissionRequest && grantResults.any { it == PackageManager.PERMISSION_GRANTED }) {
            val index = pendingLiveContactIndex
            pendingLiveContactIndex = -1
            if (index >= 0) beginLiveLocationSharing(index)
        }
        else if (requestCode == liveLocationPermissionRequest) {
            pendingLiveContactIndex = -1
            Toast.makeText(this, "Live Location के लिए Location अनुमति जरूरी है।", Toast.LENGTH_LONG).show()
        }
        else if (requestCode == locationPermissionRequest && grantResults.any { it == PackageManager.PERMISSION_GRANTED }) fetchOneTimeLocation()
        else if (requestCode == emergencyLocationPermissionRequest && grantResults.any { it == PackageManager.PERMISSION_GRANTED }) fetchLocationForEmergencySms()
        else if (requestCode == emergencyLocationPermissionRequest) askToContinueWithoutLocation("लोकेशन अनुमति नहीं मिली।")
        else if (requestCode == locationPermissionRequest) Toast.makeText(this, "लोकेशन अनुमति नहीं मिली।", Toast.LENGTH_LONG).show()
        else if (requestCode == 41 || requestCode == voicePermissionRequest) status.text = "ज़रूरी अनुमति नहीं मिली; Monitoring शुरू नहीं हुई।"
    }

    private fun currentVoiceLanguageName(): String =
        historyPrefs().getString("voice_language_name", "हिन्दी") ?: "हिन्दी"

    private fun chooseVoiceLanguage() {
        val names = arrayOf(
            "অসমীয়া (Assamese)", "বাংলা (Bengali)", "बड़ो (Bodo)", "डोगरी (Dogri)",
            "ગુજરાતી (Gujarati)", "हिन्दी (Hindi)", "ಕನ್ನಡ (Kannada)", "कॉशुर/کٲشُر (Kashmiri)",
            "कोंकणी (Konkani)", "मैथिली (Maithili)", "മലയാളം (Malayalam)", "ꯃꯤꯇꯩꯂꯣꯟ (Manipuri)",
            "मराठी (Marathi)", "नेपाली (Nepali)", "ଓଡ଼ିଆ (Odia)", "ਪੰਜਾਬੀ (Punjabi)",
            "संस्कृतम् (Sanskrit)", "ᱥᱟᱱᱛᱟᱲᱤ (Santali)", "سنڌي (Sindhi)", "தமிழ் (Tamil)",
            "తెలుగు (Telugu)", "اردو (Urdu)"
        )
        val tags = arrayOf(
            "as-IN", "bn-IN", "brx-IN", "doi-IN", "gu-IN", "hi-IN", "kn-IN", "ks-IN",
            "kok-IN", "mai-IN", "ml-IN", "mni-IN", "mr-IN", "ne-IN", "or-IN", "pa-IN",
            "sa-IN", "sat-IN", "sd-IN", "ta-IN", "te-IN", "ur-IN"
        )
        val prefs = historyPrefs()
        val selected = tags.indexOf(prefs.getString("voice_language_tag", "hi-IN") ?: "hi-IN").coerceAtLeast(0)
        AlertDialog.Builder(this)
            .setTitle("Voice पहचान की भाषा चुनें")
            .setSingleChoiceItems(names, selected) { dialog, which ->
                prefs.edit()
                    .putString("voice_language_tag", tags[which])
                    .putString("voice_language_name", names[which])
                    .apply()
                voiceLanguageButton.text = "Voice भाषा चुनें: " + names[which]
                val running = (getSystemService(ACTIVITY_SERVICE) as ActivityManager)
                    .getRunningServices(Int.MAX_VALUE)
                    .any { it.service.className == VoiceMonitorService::class.java.name }
                dialog.dismiss()
                if (running) {
                    stopService(Intent(this, VoiceMonitorService::class.java))
                    startVoiceMonitoring()
                }
                Toast.makeText(this, "चुनी गई भाषा: " + names[which] + "। Provider समर्थन पर निर्भर करेगा।", Toast.LENGTH_LONG).show()
            }
            .setNegativeButton("रद्द करें", null)
            .show()
    }

    private fun setupHandsFreeSos() {
        val contacts = org.json.JSONArray(emergencyPrefs().getString("contacts", "[]"))
        if (contacts.length() == 0) {
            AlertDialog.Builder(this).setTitle("Trusted Contact पहले जोड़ें")
                .setMessage("Automatic SOS केवल आपके पहले से सेव किए गए Trusted Contacts को भेजा जाएगा.")
                .setPositiveButton("संपर्क जोड़ें") { _, _ -> addTrustedContact() }
                .setNegativeButton("बंद करें", null).show()
            return
        }
        if (firebaseAuth.currentUser == null) {
            Toast.makeText(this, "Live location के लिए पहले BLACKAI login करें।", Toast.LENGTH_LONG).show()
            return
        }
        val required = arrayOf(Manifest.permission.SEND_SMS, Manifest.permission.CALL_PHONE,
            Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        val missing = required.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) {
            AlertDialog.Builder(this).setTitle("Automatic SOS permissions")
                .setMessage("Emergency में trusted contacts को automatic SMS/call और live location भेजने के लिए ये permissions अभी allow करें।")
                .setNegativeButton("रद्द करें", null)
                .setPositiveButton("Permissions दें") { _, _ -> requestPermissions(missing.toTypedArray(), 90) }.show()
            return
        }
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 90)
            return
        }
        if (Build.VERSION.SDK_INT >= 29 && checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            AlertDialog.Builder(this).setTitle("Background location अनुमति")
                .setMessage("Screen बंद होने पर live location चलाने के लिए App Settings में Location permission को ‘Allow all the time’ करें। यह setup emergency से पहले करना होगा।")
                .setNegativeButton("बाद में", null)
                .setPositiveButton("Settings खोलें") { _, _ ->
                    try {
                        startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.fromParts("package", packageName, null)))
                    } catch (_: Exception) {}
                }.show()
            return
        }
        AlertDialog.Builder(this).setTitle("Pre-authorized Hands-free SOS")
            .setMessage("आपकी सहमति से BLACKAI voice distress phrase पर 15 सेकंड का audible countdown देगा। Cancel SOS बोलकर रोक सकते हैं। Cancel न होने पर saved contacts को SMS, call और अधिकतम 5 घंटे live location भेजने का प्रयास होगा। Android/नेटवर्क call या SMS रोक सकता है; voice detection भी गलत हो सकती है।")
            .setNegativeButton("अभी नहीं", null)
            .setPositiveButton("मैं सहमत हूँ — enable करें") { _, _ ->
                emergencyPrefs().edit().putBoolean("hands_free_sos_enabled", true)
                    .putBoolean("voice_sos_countdown_enabled", false).apply()
                Toast.makeText(this, "Hands-free Automatic SOS enabled. Voice और Motion monitoring शुरू हो रही है।", Toast.LENGTH_LONG).show()
                startVoiceMonitoring()
                startMonitoring()
            }.show()
    }

    private fun startVoiceMonitoring() {
        val intent = Intent(this, VoiceMonitorService::class.java)
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(intent) else startService(intent)
        status.text = "Voice Detection शुरू करने का अनुरोध भेजा गया।"
        refreshDashboard()
    }

    private fun startYamnetSceneMonitoring() {
        val intent=Intent(this,YamnetSceneMonitorService::class.java)
        if(Build.VERSION.SDK_INT>=26) startForegroundService(intent) else startService(intent)
        status.text="YAMNet Audio Scene Check शुरू करने का अनुरोध भेजा गया।"
    }

    private fun startMonitoring() {
        val intent = Intent(this, MotionMonitorService::class.java)
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(intent) else startService(intent)
        status.text = "Monitoring चालू — स्थायी notification दिखाई देगा।"
        refreshDashboard()
    }
}
